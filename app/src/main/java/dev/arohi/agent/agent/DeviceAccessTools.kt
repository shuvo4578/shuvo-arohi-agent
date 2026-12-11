package dev.arohi.agent.agent

import android.content.Context
import dev.arohi.agent.device.AccessKind
import dev.arohi.agent.device.DeviceAccesses
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

const val DEVICE_ACCESS_TOOLS_OWNER = "device_access"

/** Lets the agent read which Android permissions the app really has right now. */
fun deviceAccessTools(context: Context): List<AgentTool> = listOf(
    AgentTool(
        name = "device_access_status",
        description = "Read which Android permissions this app has right now, asked from Android at this moment. " +
            "Work that needs a missing one cannot succeed. 'how' says the way each one is given: 'dialog' and " +
            "'settings_page' only by the user in the app's Permissions screen; 'adb' by the user there, or by the command " +
            "'pm grant <this app's package> <permission>' through adb_shell once the app is paired. 'package' is this app's package.",
        parameters = schema(),
        owner = DEVICE_ACCESS_TOOLS_OWNER,
        readOnly = true,
    ) {
        val states = DeviceAccesses.all.filter { it.applies }.map { it to it.granted(context) }
        ok {
            put("package", context.packageName)
            putJsonArray("accesses") {
                states.forEach { (access, granted) ->
                    addJsonObject {
                        put("id", access.id)
                        put("name", access.titleEn)
                        put("used_for", access.useEn)
                        put("granted", granted)
                        put("how", access.kind.name.lowercase())
                        if (access.kind == AccessKind.ADB) put("permission", access.permissions.first())
                    }
                }
            }
        }
    },
)
