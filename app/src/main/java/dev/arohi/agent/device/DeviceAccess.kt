package dev.arohi.agent.device

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.Settings

/** How an access is given. */
enum class AccessKind {
    /** Android shows its own Allow dialog. */
    DIALOG,

    /** The user switches it on in a system settings page. */
    SETTINGS_PAGE,

    /** Only a command over ADB can give it. */
    ADB,
}

/** One thing Android lets the app do only after the user has allowed it. */
class DeviceAccess(
    val id: String,
    val group: String,
    val kind: AccessKind,
    val titleEn: String,
    val titleBn: String,
    /** What the app can do with it. */
    val useEn: String,
    val useBn: String,
    /** Manifest permissions behind it. For [AccessKind.DIALOG] these are asked together. */
    val permissions: List<String> = emptyList(),
    /** The settings page where it is switched on, for [AccessKind.SETTINGS_PAGE]. */
    val settingsAction: String? = null,
    /** Whether [settingsAction] takes this app's package as its data. */
    val settingsForPackage: Boolean = true,
    /** The first Android version that has it. On older ones nothing has to be given. */
    val minSdk: Int = 0,
    private val check: ((Context) -> Boolean)? = null,
) {
    val applies: Boolean get() = Build.VERSION.SDK_INT >= minSdk

    /** Asks Android itself, every time; nothing is remembered. */
    fun granted(context: Context): Boolean = check?.invoke(context)
        ?: permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /**
     * Opens the settings page for this access, or the app's own settings page when it has none.
     * Returns false when the phone has no such page.
     */
    fun openSettings(context: Context): Boolean {
        val own = Uri.fromParts("package", context.packageName, null)
        val intent = when {
            settingsAction == null -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, own)
            settingsForPackage -> Intent(settingsAction, own)
            else -> Intent(settingsAction)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}

/** Every access the app knows about, in the order the Permissions screen shows them. */
object DeviceAccesses {
    const val VOICE = "voice"
    const val PEOPLE = "people"
    const val DATA = "data"
    const val PLACE = "place"
    const val NEARBY = "nearby"
    const val SPECIAL = "special"
    const val ADB = "adb"

    val GROUPS = listOf(VOICE, PEOPLE, DATA, PLACE, NEARBY, SPECIAL, ADB)

    val all: List<DeviceAccess> = listOf(
        dialog("microphone", VOICE, "Microphone", "মাইক্রোফোন", "Hear your voice", "আপনার কথা শোনা", Manifest.permission.RECORD_AUDIO),
        dialog(
            "notifications", VOICE, "Show notifications", "নোটিফিকেশন দেখানো",
            "Tell you things while the app is in the background", "অ্যাপ পেছনে থাকলেও আপনাকে জানানো",
            Manifest.permission.POST_NOTIFICATIONS, minSdk = Build.VERSION_CODES.TIRAMISU,
        ),
        dialog("camera", VOICE, "Camera", "ক্যামেরা", "See through the camera", "ক্যামেরা দিয়ে দেখা", Manifest.permission.CAMERA),
        dialog(
            "contacts", PEOPLE, "Contacts", "কনট্যাক্ট", "Find people by name, add or change a contact", "নাম ধরে মানুষ খোঁজা, কনট্যাক্ট যোগ বা বদল",
            Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS,
        ),
        dialog(
            "phone", PEOPLE, "Phone calls", "ফোন কল", "Make and answer calls, know who is calling, read the call list",
            "কল করা ও ধরা, কে কল করছে জানা, কলের তালিকা পড়া",
            Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_CALL_LOG,
        ),
        dialog(
            "sms", PEOPLE, "SMS", "এসএমএস", "Send, read and notice new text messages", "মেসেজ পাঠানো, পড়া ও নতুন মেসেজ টের পাওয়া",
            Manifest.permission.SEND_SMS, Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS,
        ),
        dialog(
            "calendar", DATA, "Calendar", "ক্যালেন্ডার", "Read your schedule and add events", "আপনার সূচি পড়া ও ইভেন্ট যোগ করা",
            Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR,
        ),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            dialog(
                "media", DATA, "Photos, videos and music", "ছবি, ভিডিও ও গান", "Find and open your media files", "আপনার মিডিয়া ফাইল খোঁজা ও খোলা",
                Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO,
            )
        } else {
            dialog(
                "media", DATA, "Photos, videos and music", "ছবি, ভিডিও ও গান", "Find and open your media files", "আপনার মিডিয়া ফাইল খোঁজা ও খোলা",
                Manifest.permission.READ_EXTERNAL_STORAGE,
            )
        },
        page(
            "all_files", DATA, "All files", "সব ফাইল", "Read and write any file in the phone's storage", "ফোনের স্টোরেজের যেকোনো ফাইল পড়া ও লেখা",
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        ) { Environment.isExternalStorageManager() },
        dialog(
            "location", PLACE, "Location", "লোকেশন", "Know where you are for weather, maps and nearby places",
            "আবহাওয়া, ম্যাপ ও কাছের জায়গার জন্য আপনার অবস্থান জানা",
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
        ),
        dialog(
            "background_location", PLACE, "Location in the background", "পেছনে থেকেও লোকেশন",
            "Know where you are while the app is not open. Android gives it only after Location",
            "অ্যাপ খোলা না থাকলেও অবস্থান জানা। আগে লোকেশন দিলে তবেই Android এটা দেয়",
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        ),
        dialog(
            "bluetooth", NEARBY, "Bluetooth devices", "ব্লুটুথ ডিভাইস", "Find and use earbuds, speakers and watches", "ইয়ারবাড, স্পিকার ও ঘড়ি খোঁজা ও ব্যবহার",
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, minSdk = Build.VERSION_CODES.S,
        ),
        dialog(
            "wifi_devices", NEARBY, "Nearby Wi-Fi devices", "কাছের ওয়াই-ফাই ডিভাইস", "Find devices on the local network", "লোকাল নেটওয়ার্কের ডিভাইস খোঁজা",
            Manifest.permission.NEARBY_WIFI_DEVICES, minSdk = Build.VERSION_CODES.TIRAMISU,
        ),
        page(
            "overlay", SPECIAL, "Show over other apps", "অন্য অ্যাপের ওপরে দেখানো", "The floating icon and the floating display",
            "ভাসমান আইকন ও ভাসমান ডিসপ্লে", Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        ) { Settings.canDrawOverlays(it) },
        page(
            "battery", SPECIAL, "No battery limits", "ব্যাটারির বাধা ছাড়া চলা", "Stay alive in the background", "পেছনে চালু থাকা",
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        ) { it.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(it.packageName) },
        page(
            "exact_alarm", SPECIAL, "Exact alarms", "ঠিক সময়ের অ্যালার্ম", "Run cron jobs at the exact minute", "ক্রন জব ঠিক মিনিটে চালানো",
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, minSdk = Build.VERSION_CODES.S,
        ) { Build.VERSION.SDK_INT < Build.VERSION_CODES.S || it.getSystemService(AlarmManager::class.java).canScheduleExactAlarms() },
        page(
            "write_settings", SPECIAL, "Change system settings", "সিস্টেম সেটিংস বদলানো", "Brightness, screen timeout and similar settings",
            "ব্রাইটনেস, স্ক্রিন টাইমআউট ও এ রকম সেটিংস", Settings.ACTION_MANAGE_WRITE_SETTINGS,
        ) { Settings.System.canWrite(it) },
        page(
            "usage", SPECIAL, "App usage", "অ্যাপ ব্যবহারের তথ্য", "Know which app is in front and how long apps were used",
            "কোন অ্যাপ সামনে আছে ও কোনটা কতক্ষণ চলেছে জানা", Settings.ACTION_USAGE_ACCESS_SETTINGS, forPackage = false,
        ) { usageAllowed(it) },
        page(
            "do_not_disturb", SPECIAL, "Do Not Disturb", "ডু নট ডিস্টার্ব", "Switch Do Not Disturb on and off", "ডু নট ডিস্টার্ব চালু ও বন্ধ করা",
            Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, forPackage = false,
        ) { it.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted },
        page(
            "install_apps", SPECIAL, "Install apps", "অ্যাপ ইনস্টল", "Open the install prompt for a downloaded app", "ডাউনলোড করা অ্যাপের ইনস্টল প্রম্পট খোলা",
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        ) { it.packageManager.canRequestPackageInstalls() },
        adb(
            "secure_settings", "Change protected settings", "সুরক্ষিত সেটিংস বদলানো", "Keep wireless debugging and its own services switched on",
            "ওয়্যারলেস ডিবাগিং ও নিজের সার্ভিস চালু রাখা", Manifest.permission.WRITE_SECURE_SETTINGS,
        ),
        adb(
            "read_logs", "Read the phone's log", "ফোনের লগ পড়া", "See why something on the phone failed", "ফোনে কিছু কেন ব্যর্থ হলো দেখা",
            Manifest.permission.READ_LOGS,
        ),
        adb(
            "dump", "Read system state", "সিস্টেমের অবস্থা পড়া", "Battery, window and app state in detail", "ব্যাটারি, উইন্ডো ও অ্যাপের বিস্তারিত অবস্থা",
            Manifest.permission.DUMP,
        ),
    )

    private fun dialog(
        id: String,
        group: String,
        titleEn: String,
        titleBn: String,
        useEn: String,
        useBn: String,
        vararg permissions: String,
        minSdk: Int = 0,
    ) = DeviceAccess(id, group, AccessKind.DIALOG, titleEn, titleBn, useEn, useBn, permissions.toList(), minSdk = minSdk)

    private fun page(
        id: String,
        group: String,
        titleEn: String,
        titleBn: String,
        useEn: String,
        useBn: String,
        action: String,
        forPackage: Boolean = true,
        minSdk: Int = 0,
        check: (Context) -> Boolean,
    ) = DeviceAccess(
        id, group, AccessKind.SETTINGS_PAGE, titleEn, titleBn, useEn, useBn,
        settingsAction = action, settingsForPackage = forPackage, minSdk = minSdk, check = check,
    )

    private fun adb(id: String, titleEn: String, titleBn: String, useEn: String, useBn: String, permission: String) =
        DeviceAccess(id, ADB, AccessKind.ADB, titleEn, titleBn, useEn, useBn, listOf(permission))

    private fun usageAllowed(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }
}
