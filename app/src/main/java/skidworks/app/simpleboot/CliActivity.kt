package skidworks.app.simpleboot

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import skidworks.app.simpleboot.util.MountController
import skidworks.app.simpleboot.util.MountMethod
import skidworks.app.simpleboot.util.MountStateStore
import skidworks.app.simpleboot.util.UsbMode
import java.io.File

/**
 * Headless command line front-end for SimpleBoot.
 *
 * It reuses [MountController] so CLI mounts and UI mounts share the same
 * state, gadget and victim-restore logic.
 *
 * Invoke it with an explicit intent (root or shell uid only):
 *
 *   am start -n skidworks.app.simpleboot/.CliActivity \
 *       --es action mount \
 *       --es image /storage/emulated/0/SimpleBootISOs/foo.iso \
 *       --es method configfs \
 *       --es mode cdrom
 *
 *   am start -n skidworks.app.simpleboot/.CliActivity --es action unmount
 *   am start -n skidworks.app.simpleboot/.CliActivity --es action status
 *
 * The result is written to
 *   /data/local/tmp/simpleboot-cli/result.json
 * (and to the app's private files directory) as JSON.
 */
class CliActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Access is guarded by android.permission.DUMP in the manifest: only
        // root and the shell uid hold it, regular apps cannot launch us.
        val action = intent?.getStringExtra("action")?.lowercase() ?: "status"
        val image = intent?.getStringExtra("image")
        val method = intent?.getStringExtra("method") ?: "configfs"
        val mode = intent?.getStringExtra("mode") ?: "hdd"
        val readOnly = intent?.getBooleanExtra("ro", true) ?: true
        val startedAt = SystemClock.elapsedRealtime()

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { execute(action, image, method, mode, readOnly) }
                    .getOrElse { error ->
                        JSONObject()
                            .put("ok", false)
                            .put("action", action)
                            .put("message", error.message ?: error.javaClass.simpleName)
                    }
            }
            result.put("action", action)
            result.put("time_ms", SystemClock.elapsedRealtime() - startedAt)
            publish(result)
            finish()
        }
    }

    private fun execute(
        action: String,
        image: String?,
        method: String,
        mode: String,
        readOnly: Boolean
    ): JSONObject = when (action) {
        "mount" -> {
            val path = image ?: throw IllegalArgumentException("--es image is required for mount")
            val mountMethod = parseMethod(method)
            val usbMode = parseMode(mode)
            val outcome = MountController.mount(
                this, path, mountMethod, usbMode, readOnly = readOnly
            )
            jsonResult(outcome.success, outcome.message)
        }

        "unmount", "umount" -> {
            val outcome = MountController.unmount(this)
            jsonResult(outcome.success, outcome.message)
        }

        "status" -> {
            val mount = MountController.currentMount(this)
            JSONObject()
                .put("ok", true)
                .put("message", if (mount == null) "Not mounted" else "Mounted")
                .put("mounted", mount?.let { describe(it) } ?: JSONObject.NULL)
        }

        else -> jsonResult(false, "Unknown action '$action' (expected mount, unmount or status)")
    }

    private fun jsonResult(ok: Boolean, message: String): JSONObject {
        val mount = MountController.currentMount(this)
        return JSONObject()
            .put("ok", ok)
            .put("message", message)
            .put("mounted", mount?.let { describe(it) } ?: JSONObject.NULL)
    }

    private fun describe(mount: MountStateStore.MountInfo): JSONObject = JSONObject()
        .put("file", mount.filePath)
        .put("method", mount.method?.name)
        .put("usb_mode", mount.usbMode)
        .put("read_only", mount.readOnly)
        .put("gadget", mount.gadget)
        .put("udc", mount.usbConfiguration?.udc)
        .put("victim_gadget", mount.usbConfiguration?.victimGadget)
        .put("victim_udc", mount.usbConfiguration?.victimUdc)

    private fun parseMethod(value: String): MountMethod = when (value.lowercase()) {
        "configfs" -> MountMethod.CONFIGFS
        "legacy" -> MountMethod.LEGACY
        "loopback" -> MountMethod.LOOPBACK
        "pixel" -> MountMethod.PIXEL
        else -> MountMethod.AUTO
    }

    private fun parseMode(value: String): UsbMode = when (value.lowercase()) {
        "cdrom", "cd-rom", "cd" -> UsbMode.CD_ROM
        else -> UsbMode.USB_HDD
    }

    private fun publish(result: JSONObject) {
        val json = result.toString(2) + "\n"
        runCatching { File(filesDir, "cli-result.json").writeText(json) }
        runCatching {
            Shell.cmd(
                "mkdir -p /data/local/tmp/simpleboot-cli && " +
                    "cat > /data/local/tmp/simpleboot-cli/result.json <<'SBEOF'\n" +
                    json +
                    "SBEOF\n" +
                    "chmod 644 /data/local/tmp/simpleboot-cli/result.json"
            ).exec()
        }
    }
}
