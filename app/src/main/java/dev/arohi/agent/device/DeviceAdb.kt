package dev.arohi.agent.device

import android.content.Context
import android.os.Build
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import android.util.Base64
import dev.arohi.agent.data.AppLog
import dev.arohi.agent.data.SecretVault
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Something with the phone's own ADB did not work. The message is safe to show. */
class AdbException(message: String) : Exception(message)

/**
 * What a shell command really gave back. [exitCode] is null when the shell never reported one,
 * which happens when the command timed out, was cut off, or left a quote open.
 */
class ShellResult(val output: String, val exitCode: Int?, val timedOut: Boolean, val truncated: Boolean)

private const val EXIT_MARK = "__arohi_exit:"

/** Appends a line that makes the shell print the command's exit code after its output. */
internal fun withExitMark(command: String): String = "$command\necho $EXIT_MARK$?"

/** Splits the raw shell output into the command's own output and the exit code printed after it. */
internal fun parseShellOutput(raw: String, timedOut: Boolean, truncated: Boolean): ShellResult {
    val at = raw.lastIndexOf(EXIT_MARK)
    val code = if (at < 0) null else raw.substring(at + EXIT_MARK.length).trim().toIntOrNull()
    val output = if (at < 0 || code == null) raw else raw.substring(0, at)
    return ShellResult(output.replace("\r\n", "\n").trimEnd(), code, timedOut, truncated)
}

/**
 * The phone's own ADB, reached over wireless debugging from inside the app. It is paired once
 * with the six-digit code Android shows; after that it can run shell commands with the rights
 * of the `shell` user for as long as wireless debugging is switched on.
 */
class DeviceAdb(private val context: Context, private val vault: SecretVault, private val log: AppLog) {
    private val lock = Mutex()
    private var manager: Manager? = null

    /**
     * Pairs with the code shown in Settings, Wireless debugging, "Pair device with pairing code".
     * That window has to be open while this runs.
     */
    suspend fun pair(code: String) = work {
        val service = find(AdbMdns.SERVICE_TYPE_TLS_PAIRING) ?: throw AdbException(
            "The phone is not offering pairing right now. Wi-Fi must be connected and the " +
                "'Pair device with pairing code' window in Wireless debugging must be open",
        )
        val paired = try {
            manager().pair(service.host, service.port, code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The library declares a plain Exception here; every kind means the pairing did not happen.
            log.error(TAG, "Pairing failed", e)
            throw AdbException("Pairing failed: ${e.message ?: e.javaClass.simpleName}. The code may be wrong or already used")
        }
        if (!paired) throw AdbException("The phone refused the pairing")
        log.info(TAG, "Paired with the phone's wireless debugging")
    }

    /** Opens the connection if it is not open. Throws when the phone does not let the app in. */
    suspend fun connect() {
        work { open() }
    }

    /**
     * Runs [command] as the phone's `shell` user and waits until it ends or [timeoutMillis] pass.
     * The result is what the shell really printed; this never decides whether the command did its job.
     */
    suspend fun shell(command: String, timeoutMillis: Long = DEFAULT_SHELL_MILLIS): ShellResult = work {
        val adb = open()
        val stream = try {
            adb.openStream("shell:${withExitMark(command)}")
        } catch (e: IOException) {
            drop(adb)
            throw AdbException("The command could not be sent: ${e.message}")
        } catch (_: InterruptedException) {
            drop(adb)
            throw AdbException("The phone did not answer when the command was sent")
        }
        val timedOut = AtomicBoolean(false)
        val bytes = ByteArrayOutputStream()
        var truncated = false
        coroutineScope {
            val watchdog = launch {
                delay(timeoutMillis)
                timedOut.set(true)
                // Closing the stream is the only way to end a read that is waiting.
                closeQuietly(stream)
            }
            try {
                val input = stream.openInputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer, 0, buffer.size)
                    if (count < 0) break
                    bytes.write(buffer, 0, count)
                    if (bytes.size() > MAX_OUTPUT_BYTES) {
                        truncated = true
                        break
                    }
                }
            } catch (e: IOException) {
                if (!timedOut.get()) {
                    drop(adb)
                    throw AdbException("The connection broke while the command was running: ${e.message}")
                }
            } finally {
                watchdog.cancel()
                closeQuietly(stream)
            }
        }
        parseShellOutput(bytes.toString(Charsets.UTF_8.name()), timedOut.get(), truncated)
    }

    /** Asks Android, through ADB, to give this app [permission]. The caller must read the real state afterwards. */
    suspend fun grant(permission: String): ShellResult = shell("pm grant ${context.packageName} $permission")

    private suspend fun <T> work(block: suspend () -> T): T = withContext(Dispatchers.IO) { lock.withLock { block() } }

    private fun open(): Manager {
        val adb = manager()
        if (adb.isConnected) return adb
        try {
            adb.connectTls(context, FIND_MILLIS)
        } catch (_: AdbPairingRequiredException) {
            throw AdbException("The app is not paired with this phone's wireless debugging yet. The user pairs it in the Permissions screen")
        } catch (_: InterruptedException) {
            throw AdbException("Wireless debugging was not found. It must be switched on in Developer options, with Wi-Fi connected")
        } catch (e: IOException) {
            log.error(TAG, "Connecting failed", e)
            throw AdbException("Wireless debugging could not be reached: ${e.message}")
        }
        if (!adb.isConnected) throw AdbException("The phone did not accept the connection")
        return adb
    }

    /** Ends a connection that no longer works, so the next call opens a new one. */
    private fun drop(adb: Manager) {
        try {
            adb.disconnect()
        } catch (e: IOException) {
            log.warn(TAG, "Closing the broken connection failed: ${e.message}")
        }
    }

    private fun closeQuietly(stream: Closeable) {
        try {
            stream.close()
        } catch (e: IOException) {
            log.warn(TAG, "Closing the command stream failed: ${e.message}")
        }
    }

    private suspend fun find(serviceType: String): Service? {
        val found = CompletableDeferred<Service>()
        val mdns = AdbMdns(context, serviceType) { host, port ->
            val address = host?.hostAddress
            if (address != null && port > 0) found.complete(Service(address, port))
        }
        mdns.start()
        return try {
            withTimeoutOrNull(FIND_MILLIS) { found.await() }
        } finally {
            mdns.stop()
        }
    }

    private fun manager(): Manager {
        manager?.let { return it }
        val made = load()
        manager = made
        return made
    }

    private fun load(): Manager = try {
        val storedKey = vault.get(KEY_NAME)
        val storedCertificate = vault.get(CERTIFICATE_NAME)
        if (storedKey != null && storedCertificate != null) {
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(storedKey, Base64.NO_WRAP)))
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(Base64.decode(storedCertificate, Base64.NO_WRAP).inputStream())
            Manager(key, certificate)
        } else {
            newIdentity()
        }
    } catch (e: GeneralSecurityException) {
        log.error(TAG, "The ADB key could not be prepared", e)
        throw AdbException("The app's ADB key could not be prepared: ${e.message}")
    } catch (e: IOException) {
        log.error(TAG, "The ADB key could not be prepared", e)
        throw AdbException("The app's ADB key could not be prepared: ${e.message}")
    }

    /** Makes the key and certificate the phone will remember this app by, and stores them encrypted. */
    private fun newIdentity(): Manager {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.generateKeyPair()
        val name = X500Name("CN=$DEVICE_NAME")
        val from = Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1))
        val until = Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(VALID_DAYS))
        val extensions = CertificateExtensions().apply {
            set("SubjectKeyIdentifier", SubjectKeyIdentifierExtension(KeyIdentifier(pair.public).identifier))
            set("PrivateKeyUsage", PrivateKeyUsageExtension(from, until))
        }
        val info = X509CertInfo().apply {
            set("version", CertificateVersion(2))
            set("serialNumber", CertificateSerialNumber(SecureRandom().nextInt() and Int.MAX_VALUE))
            set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(SIGNATURE)))
            set("subject", CertificateSubjectName(name))
            set("key", CertificateX509Key(pair.public))
            set("validity", CertificateValidity(from, until))
            set("issuer", CertificateIssuerName(name))
            set("extensions", extensions)
        }
        val certificate = X509CertImpl(info).apply { sign(pair.private, SIGNATURE) }
        vault.put(KEY_NAME, Base64.encodeToString(pair.private.encoded, Base64.NO_WRAP))
        vault.put(CERTIFICATE_NAME, Base64.encodeToString(certificate.encoded, Base64.NO_WRAP))
        log.info(TAG, "Made a new ADB key for this app")
        return Manager(pair.private, certificate)
    }

    private class Service(val host: String, val port: Int)

    /** Never closed: closing destroys the private key. A dead connection is ended with disconnect. */
    private class Manager(private val key: PrivateKey, private val certificate: Certificate) : AbsAdbConnectionManager() {
        init {
            setApi(Build.VERSION.SDK_INT)
            setTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
        }

        override fun getPrivateKey(): PrivateKey = key

        override fun getCertificate(): Certificate = certificate

        override fun getDeviceName(): String = DEVICE_NAME
    }

    private companion object {
        const val TAG = "adb"
        const val DEVICE_NAME = "Arohi"
        const val KEY_NAME = "adb.private_key"
        const val CERTIFICATE_NAME = "adb.certificate"
        const val SIGNATURE = "SHA512withRSA"
        const val VALID_DAYS = 365L * 30
        const val FIND_MILLIS = 8_000L
        const val CONNECT_SECONDS = 10L
        const val DEFAULT_SHELL_MILLIS = 30_000L
        const val MAX_OUTPUT_BYTES = 200_000
    }
}
