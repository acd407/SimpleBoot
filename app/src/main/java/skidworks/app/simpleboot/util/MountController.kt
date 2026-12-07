package skidworks.app.simpleboot.util

import android.content.Context
import com.topjohnwu.superuser.Shell
import java.io.File
import skidworks.app.simpleboot.model.MountResult

enum class MountMethod { AUTO, CONFIGFS, LEGACY, LOOPBACK, PIXEL }

enum class UsbMode { USB_HDD, CD_ROM }

object MountController {
    private val configFsRoots = listOf("/config/usb_gadget", "/sys/kernel/config/usb_gadget")
    private const val gadgetName = "simpleboot"
    private const val functionName = "mass_storage.simpleboot"
    private const val vendorId = "0x18d1"
    private const val productId = "0x4e21"
    private const val maxPower = "500"
    private const val configAttributes = "0x80"
    private const val maximumCdRomBytes = 256L * 60 * 75 * 2048
    private const val legacyUsb = "/sys/class/android_usb/android0"
    private const val legacyLun = "$legacyUsb/f_mass_storage/lun"
    private val loopPath = Regex("/dev/(?:block/)?loop[0-9]+")
    private const val bootIdPath = "/proc/sys/kernel/random/boot_id"
    private const val typecPortType = "/sys/class/typec/port0/port_type"

    @Synchronized
    fun mount(
        context: Context,
        isoPath: String,
        method: MountMethod,
        mode: UsbMode = UsbMode.USB_HDD,
        lun: Int = 0,
        readOnly: Boolean = true
    ): MountResult {
        if (!readOnly && mode == UsbMode.CD_ROM && method != MountMethod.LOOPBACK) {
            return MountResult(false, "CD-ROM is read-only. Select USB HDD for read/write access.")
        }
        if (!File(isoPath).isFile) return MountResult(false, "File does not exist.")
        if (mode == UsbMode.CD_ROM && method != MountMethod.LOOPBACK &&
            File(isoPath).length() > maximumCdRomBytes) {
            return MountResult(false, "CD-ROM mode holds at most 2.2 GiB. Mount this image as USB HDD.")
        }
        if (lun < 0) return MountResult(false, "Invalid LUN.")
        if (!Shell.getShell().isRoot) return MountResult(false, "Root access is required.")
        val bootId = read(bootIdPath) ?: return MountResult(false, "Could not identify this boot.")
        if (currentMount(context) != null) {
            return MountResult(false, "Unmount the current image before mounting another.")
        }

        val methods = if (method == MountMethod.AUTO) {
            listOf(MountMethod.CONFIGFS, MountMethod.LEGACY, MountMethod.LOOPBACK)
        } else {
            listOf(method)
        }
        var error = ""
        for (backend in methods) {
            try {
                val state = MountStateStore.MountInfo(
                    filePath = isoPath,
                    loopDevice = "",
                    mountTime = System.currentTimeMillis(),
                    lun = lun.toString(),
                    method = backend,
                    bootId = bootId,
                    readOnly = readOnly,
                    usbMode = mode.name
                )
                when (backend) {
                    MountMethod.CONFIGFS, MountMethod.PIXEL -> mountConfigFs(context, state, mode)
                    MountMethod.LEGACY -> mountLegacy(context, state, mode)
                    MountMethod.LOOPBACK -> attachLoop(context, state)
                    MountMethod.AUTO -> error("AUTO must resolve to a concrete mount method")
                }
                val loop = MountStateStore.load(context)?.loopDevice?.ifEmpty { null }
                LogManager.logMount(context, File(isoPath).name, loop ?: backend.name)
                return MountResult(true, "Mounted using ${backend.name}.", loop)
            } catch (failure: MountFailure) {
                error = failure.message.orEmpty()
                LogManager.logToFile(context, "[mount] $backend: $error")
                val state = MountStateStore.load(context)
                if (state != null) {
                    val rollback = release(context, state)
                    if (!rollback.success) return MountResult(false, "$error ${rollback.message}")
                }
            }
        }
        return MountResult(false, error)
    }

    @Synchronized
    fun unmount(context: Context): MountResult {
        if (!Shell.getShell().isRoot) return MountResult(false, "Root access is required.")
        val state = currentMount(context) ?: return MountResult(false, "Nothing is currently mounted.")
        return release(context, state)
    }

    @Synchronized
    fun currentMount(context: Context): MountStateStore.MountInfo? {
        val state = MountStateStore.load(context) ?: return null
        val bootId = read(bootIdPath) ?: return state
        if (state.bootId == null || state.bootId == bootId) return state
        return if (MountStateStore.clear(context)) null else state
    }

    /**
     * Cheap health check used by [MountGuardService]. One shell round trip.
     */
    @Synchronized
    fun verify(context: Context): Boolean {
        val state = MountStateStore.load(context) ?: return false
        if (state.method != MountMethod.CONFIGFS && state.method != MountMethod.PIXEL) return false
        if (!state.ownedGadget) return false
        val gadget = state.gadget ?: return false
        val config = state.usbConfiguration?.path ?: return false
        val controller = state.usbConfiguration?.udc?.ifEmpty { null } ?: return false
        if (!isDirectory(gadget)) return false
        val function = "$gadget/functions/$functionName"
        val lun = lunPath(function, state.lun)
        val bootCheck = state.bootId?.let {
            "test \"\$(cat $bootIdPath)\" = ${quote(it)} && "
        }.orEmpty()
        val script = bootCheck + "test -L ${quote("$config/simpleboot")} && " +
            "[ -n \"\$(cat ${quote("$lun/file")} 2>/dev/null)\" ] && " +
            "[ \"\$(cat ${quote("$gadget/UDC")} 2>/dev/null)\" = ${quote(controller)} ] && echo OK"
        return output(script) == "OK"
    }

    /**
     * Rebuilds whatever Android's USB stack removed while the image is mounted.
     */
    @Synchronized
    fun reassert(context: Context): Boolean {
        if (!Shell.getShell().isRoot) return false
        var state = MountStateStore.load(context) ?: return false
        if (state.method != MountMethod.CONFIGFS && state.method != MountMethod.PIXEL) return false
        if (!state.ownedGadget) return false
        val currentBoot = read(bootIdPath)
        if (state.bootId != null && currentBoot != null && currentBoot != state.bootId) {
            MountStateStore.clear(context)
            return false
        }
        val gadget = state.gadget ?: return false
        val config = state.usbConfiguration?.path ?: return false
        val controller = state.usbConfiguration?.udc?.ifEmpty { null } ?: return false
        val mode = runCatching { UsbMode.valueOf(state.usbMode ?: UsbMode.USB_HDD.name) }
            .getOrDefault(UsbMode.USB_HDD)
        val function = "$gadget/functions/$functionName"
        val lun = lunPath(function, state.lun)
        return try {
            if (!isDirectory(gadget)) {
                state = createGadget(context, state, mode)
            } else {
                if (!isDirectory(function)) {
                    checked("Recreate the mass-storage function", "mkdir ${quote(function)}")
                }
                if (!isDirectory(lun)) checked("Recreate the USB LUN", "mkdir ${quote(lun)}")
                if (read("$lun/file").isNullOrEmpty()) {
                    // f_mass_storage can back directly on the image; the loop
                    // fallback is only for kernels/hosts that cannot open it.
                    if (run(write("$lun/file", state.filePath)).isSuccess) {
                        LogManager.logToFile(context, "[guard] reattached the image directly")
                    } else {
                        checked("Reattach the USB image", write("$lun/file", attachLoop(context, state)))
                    }
                    // The host may have cached a zero capacity while the LUN was
                    // empty; a rebind makes it re-read the medium.
                    run(write("$gadget/UDC", ""))
                    run(write("$gadget/UDC", controller))
                }
                if (!run("test -L ${quote("$config/simpleboot")}").isSuccess) {
                    checked("Relink the USB function", "ln -s ${quote(function)} ${quote("$config/simpleboot")}")
                }
            }
            for (other in gadgetDirs()) {
                if (other == gadget) continue
                val foreignUdc = read("$other/UDC")
                if (foreignUdc.isNullOrEmpty()) continue
                checked("Release Android's USB gadget", write("$other/UDC", ""), "sleep 0.4")
                state = state.copy(usbConfiguration = state.usbConfiguration?.copy(
                    victimGadget = other, victimUdc = foreignUdc))
                save(context, state)
            }
            if (read("$gadget/UDC") != controller) {
                checked("Reconnect SimpleBoot's USB gadget", write("$gadget/UDC", controller))
            }
            LogManager.logToFile(context, "[guard] USB gadget restored.")
            true
        } catch (failure: MountFailure) {
            LogManager.logToFile(context, "[guard] restore failed: ${failure.message}")
            false
        }
    }

    private fun mountConfigFs(context: Context, state: MountStateStore.MountInfo, mode: UsbMode) {
        run("modprobe libcomposite")
        run("modprobe usb_f_mass_storage")
        if (configFsRoots.none(::isDirectory)) {
            run("mount -t configfs configfs /sys/kernel/config")
        }
        val root = configFsRoots.firstOrNull(::isDirectory)
            ?: throw MountFailure("ConfigFS is unavailable.")
        val gadget = "$root/$gadgetName"
        if (isDirectory(gadget)) throw MountFailure("SimpleBoot's USB gadget already exists.")

        val victim = boundGadget()
        val victimUdc = victim?.let { read("$it/UDC")?.ifEmpty { null } }
        val controller = victimUdc
            ?: output("getprop sys.usb.controller")?.trim()
                ?.takeIf { it.isNotEmpty() && isDirectory("/sys/class/udc/$it") }
            ?: children("/sys/class/udc").firstOrNull()?.substringAfterLast('/')
            ?: throw MountFailure("No USB device controller found.")

        val config = "$gadget/configs/b.1"
        val saved = state.copy(
            gadget = gadget,
            ownedGadget = true,
            usbConfiguration = MountStateStore.UsbConfiguration(
                path = config,
                udc = controller,
                vendorId = vendorId,
                productId = productId,
                links = emptyMap(),
                victimGadget = victim,
                victimUdc = victimUdc
            )
        )
        save(context, saved)
        val active = createGadget(context, saved, mode)
        detachGadget(victim)
        bindGadget(active)
        forceDeviceRole(context)
    }

    /**
     * A real USB stick is a fixed sink on its Type-C port.  Left as a DRP the
     * phone races the host for the source role and often wins, so the host
     * stays a device and never enumerates the drive.  Forcing the port to sink
     * is best effort: older kernels reject the write while no connection can
     * be established.
     */
    private fun forceDeviceRole(context: Context) {
        if (!run("test -w ${quote(typecPortType)}").isSuccess) return
        if (run(write(typecPortType, "sink")).isSuccess) {
            LogManager.logToFile(context, "[usb] Type-C port forced to sink.")
        } else {
            LogManager.logToFile(context, "[usb] Type-C port sink request was rejected; keeping DRP.")
        }
    }

    private fun restoreDualRole() {
        if (!run("test -w ${quote(typecPortType)}").isSuccess) return
        run(write(typecPortType, "dual"))
    }

    /**
     * Creates the SimpleBoot gadget with its function, LUN and backing file.
     * Expects the gadget directory to be absent.
     */
    private fun createGadget(
        context: Context,
        state: MountStateStore.MountInfo,
        mode: UsbMode
    ): MountStateStore.MountInfo {
        val gadget = state.gadget ?: throw MountFailure("The USB gadget path is missing.")
        val config = state.usbConfiguration?.path ?: "$gadget/configs/b.1"
        val function = "$gadget/functions/$functionName"
        checked("Create the USB gadget",
            "mkdir ${quote(gadget)}",
            "mkdir ${quote("$gadget/strings/0x409")} ${quote(config)}",
            write("$gadget/idVendor", vendorId),
            write("$gadget/idProduct", productId),
            write("$gadget/strings/0x409/manufacturer", "SimpleBoot"),
            write("$gadget/strings/0x409/product", "SimpleBoot USB"),
            write("$gadget/strings/0x409/serialnumber", "SB${state.mountTime}"),
            write("$config/MaxPower", maxPower),
            write("$config/bmAttributes", configAttributes))
        checked("Create the mass-storage function", "mkdir ${quote(function)}")
        val lun = lunPath(function, state.lun)
        if (!isDirectory(lun)) checked("Create the USB LUN", "mkdir ${quote(lun)}")
        configureLun(lun, mode, state.readOnly)
        val attached = run(write("$lun/file", state.filePath)).isSuccess
        // The gadget can open a backing file read-only even when ro was set to 0.
        if (!attached || (!state.readOnly && read("$lun/ro") == "1")) {
            if (attached) checked("Release the read-only USB image", write("$lun/file", ""))
            checked("Attach the image to the USB LUN", write("$lun/file", attachLoop(context, state)))
        }
        verifyLunAccess(lun, state.readOnly)
        checked("Link the USB function", "ln -s ${quote(function)} ${quote("$config/simpleboot")}")
        val active = MountStateStore.load(context) ?: state
        val withLinks = active.copy(
            usbConfiguration = active.usbConfiguration?.copy(links = functionLinks(config)))
        save(context, withLinks)
        return withLinks
    }

    private fun detachGadget(victim: String?) {
        if (victim == null || !isDirectory(victim)) return
        if (read("$victim/UDC").isNullOrEmpty()) return
        checked("Detach Android's USB gadget", write("$victim/UDC", ""), "sleep 0.5")
    }

    private fun bindGadget(state: MountStateStore.MountInfo) {
        val gadget = state.gadget ?: throw MountFailure("The USB gadget path is missing.")
        val controller = state.usbConfiguration?.udc?.ifEmpty { null }
            ?: throw MountFailure("The saved USB controller is missing.")
        checked("Connect the USB mass-storage gadget", write("$gadget/UDC", controller))
        if (read("$gadget/UDC") != controller) {
            throw MountFailure("The USB controller did not accept SimpleBoot's gadget.")
        }
    }

    private fun mountLegacy(context: Context, state: MountStateStore.MountInfo, mode: UsbMode) {
        val functions = read("$legacyUsb/functions") ?: throw MountFailure("Legacy USB is unavailable.")
        val enabled = read("$legacyUsb/enable") ?: throw MountFailure("Legacy USB is unavailable.")
        if (read("$legacyLun/file") != "") throw MountFailure("The legacy USB LUN is unavailable or busy.")
        val legacyState = state.copy(
            legacyFunctions = functions,
            legacyEnabled = enabled,
            legacyCdrom = read("$legacyLun/cdrom"),
            legacyReadOnly = read("$legacyLun/ro")
        )
        val loop = attachLoop(context, legacyState)
        checked("Select legacy USB mass storage",
            write("$legacyUsb/enable", "0"),
            write("$legacyUsb/functions", "mass_storage"))
        configureLun(legacyLun, mode, state.readOnly)
        checked("Attach the image to the legacy USB LUN", write("$legacyLun/file", loop))
        verifyLunAccess(legacyLun, state.readOnly)
        checked("Connect legacy USB mass storage", write("$legacyUsb/enable", "1"))
    }

    private fun configureLun(lun: String, mode: UsbMode, readOnly: Boolean) {
        checked("Configure the USB LUN",
            write("$lun/cdrom", if (mode == UsbMode.CD_ROM) "1" else "0"),
            write("$lun/ro", if (readOnly) "1" else "0"))
        if (run("test -e ${quote("$lun/removable")}").isSuccess) {
            checked("Set removable media", write("$lun/removable", "1"))
        }
    }

    private fun verifyLunAccess(lun: String, readOnly: Boolean) {
        if (!readOnly && read("$lun/ro") != "0") {
            throw MountFailure("The USB gadget could not open the image for writing.")
        }
    }

    private fun attachLoop(context: Context, state: MountStateStore.MountInfo): String {
        run("modprobe loop")
        val losetup = findLosetup()
        val loop = output("$losetup -f")?.takeIf(loopPath::matches)
            ?: throw MountFailure("No available loop device.")
        save(context, state.copy(loopDevice = loop))
        val accessFlag = if (state.readOnly) " -r" else ""
        checked("Attach the loop device", "$losetup$accessFlag ${quote(loop)} ${quote(state.filePath)}")
        val backing = loopBackingFile(loop)
        if (backing != null) save(context, state.copy(loopDevice = loop, loopBackingFile = backing))
        if (!state.readOnly && read("/sys/block/${File(loop).name}/ro") != "0") {
            throw MountFailure("The loop device could not open the image for writing.")
        }
        return loop
    }

    private fun release(context: Context, state: MountStateStore.MountInfo): MountResult {
        return try {
            when (state.method) {
                MountMethod.CONFIGFS, MountMethod.PIXEL -> {
                    if (state.ownedGadget) releaseOwnGadget(state) else releaseConfigFs(context, state)
                }
                MountMethod.LEGACY -> releaseLegacy(state)
                MountMethod.LOOPBACK -> Unit
                null -> releaseOlderMount(context, state)
                MountMethod.AUTO -> throw MountFailure("Unknown saved mount backend.")
            }
            detachLoop(state)
            if (!MountStateStore.clear(context)) throw MountFailure("Could not clear mount state.")
            LogManager.logUnmount(context, File(state.filePath).name, state.loopDevice)
            MountResult(true, "Unmount successful.")
        } catch (failure: MountFailure) {
            LogManager.logToFile(context, "[unmount] ${failure.message}")
            MountResult(false, "${failure.message} Retry unmount to finish cleanup.")
        }
    }

    /**
     * Removes SimpleBoot's own gadget and hands the USB controller back to Android.
     */
    private fun releaseOwnGadget(state: MountStateStore.MountInfo) {
        val gadget = state.gadget ?: throw MountFailure("The saved USB gadget path is missing.")
        val function = "$gadget/functions/$functionName"
        restoreDualRole()
        if (isDirectory(gadget)) {
            disconnectGadget(gadget)
            val lun = lunPath(function, state.lun)
            if (!read("$lun/file").isNullOrEmpty()) {
                checked("Release the USB image", write("$lun/file", ""))
            }
            checked("Remove the SimpleBoot USB function",
                "rm -f ${quote("$gadget/configs/b.1/simpleboot")}",
                removeDirectory(lun, optionalDefault = state.lun == "0"),
                removeDirectory(function),
                removeDirectory("$gadget/configs/b.1"),
                removeDirectory("$gadget/strings/0x409"),
                removeDirectory(gadget))
        }
        restoreVictimGadget(state)
    }

    private fun restoreVictimGadget(state: MountStateStore.MountInfo) {
        val config = state.usbConfiguration ?: return
        val victim = config.victimGadget ?: return
        val udc = config.victimUdc ?: return
        if (!isDirectory(victim)) return
        if (!read("$victim/UDC").isNullOrEmpty()) return
        checked("Restore Android's USB gadget", write("$victim/UDC", udc))
    }

    /**
     * Releases a gadget created by an older SimpleBoot that reused Android's gadget.
     */
    private fun releaseConfigFs(context: Context, state: MountStateStore.MountInfo) {
        val gadget = state.gadget ?: throw MountFailure("The saved USB gadget path is missing.")
        if (state.ownedGadget && !isDirectory(gadget)) return
        val function = "$gadget/functions/mass_storage.simpleboot"
        state.usbConfiguration?.let { snapshot ->
            val storageLink = "${snapshot.path}/simpleboot"
            val currentLinks = functionLinks(snapshot.path)
            val currentUdc = read("$gadget/UDC")
                ?: throw MountFailure("Could not read the USB controller binding.")
            // Once Android has taken over again, leave its active configuration alone.
            val needsRestore = storageLink in currentLinks || currentUdc.isEmpty()
            if (needsRestore) {
                disconnectGadget(gadget)
                checked("Unlink the SimpleBoot USB function", "rm -f ${quote(storageLink)}")
                for ((link, target) in snapshot.links) {
                    if (currentLinks[link] != target) {
                        checked("Restore the Android USB function",
                            "rm -f ${quote(link)}", "ln -s ${quote(target)} ${quote(link)}")
                    }
                }
                if (read("$gadget/idVendor") != snapshot.vendorId) {
                    checked("Restore Android's USB vendor ID", write("$gadget/idVendor", snapshot.vendorId))
                }
                if (read("$gadget/idProduct") != snapshot.productId) {
                    checked("Restore Android's USB product ID", write("$gadget/idProduct", snapshot.productId))
                }
                if (snapshot.udc.isNotEmpty()) {
                    checked("Reconnect Android's USB gadget", write("$gadget/UDC", snapshot.udc))
                }
            }
            save(context, state.copy(usbConfiguration = null))
        }

        val lun = "$function/lun.${state.lun}"
        val file = if (state.lun == "0" && isDirectory("$function/lun")) "$function/lun/file" else "$lun/file"
        if (!read(file).isNullOrEmpty()) checked("Release the USB image", write(file, ""))
        checked("Remove the SimpleBoot USB function",
            removeDirectory(lun, optionalDefault = state.lun == "0"),
            removeDirectory(function))
        if (state.ownedGadget) {
            checked("Remove the SimpleBoot USB gadget",
                removeDirectory("$gadget/configs/b.1"),
                removeDirectory("$gadget/strings/0x409"),
                removeDirectory(gadget))
        }
    }

    private fun disconnectGadget(gadget: String) {
        if (!isDirectory(gadget)) return
        val udc = read("$gadget/UDC") ?: return
        if (udc.isNotEmpty()) {
            checked("Disconnect the USB gadget", write("$gadget/UDC", ""), "sleep 0.35")
        }
    }

    private fun functionLinks(config: String): Map<String, String> {
        val entries = output("ls -1 ${quote(config)}")
            ?: throw MountFailure("Could not read the USB configuration.")
        val links = mutableMapOf<String, String>()
        for (entry in entries.lineSequence().filter(String::isNotEmpty)) {
            val path = "$config/$entry"
            if (run("test -L ${quote(path)}").isSuccess) {
                links[path] = output("readlink -f ${quote(path)}")
                    ?: throw MountFailure("Could not read the USB function link $path.")
            }
        }
        return links
    }

    private fun releaseLegacy(state: MountStateStore.MountInfo) {
        val functions = state.legacyFunctions ?: throw MountFailure("Saved legacy USB functions are missing.")
        val enabled = state.legacyEnabled ?: throw MountFailure("Saved legacy USB state is missing.")
        val backing = read("$legacyLun/file")
        val ownsBacking = isBackingFile(backing, state)
        if (!backing.isNullOrEmpty() && !ownsBacking) {
            throw MountFailure("The legacy USB LUN is in use by another mount.")
        }
        val cdrom = state.legacyCdrom
        val readOnly = state.legacyReadOnly
        val mediaChanged = (cdrom != null && read("$legacyLun/cdrom") != cdrom) ||
            (readOnly != null && read("$legacyLun/ro") != readOnly)
        if (ownsBacking || read("$legacyUsb/functions") != functions || mediaChanged) {
            checked("Disable legacy USB", write("$legacyUsb/enable", "0"))
            if (ownsBacking) checked("Release the legacy USB image", write("$legacyLun/file", ""))
            if (cdrom != null) checked("Restore legacy CD-ROM mode", write("$legacyLun/cdrom", cdrom))
            if (readOnly != null) checked("Restore legacy write protection", write("$legacyLun/ro", readOnly))
            checked("Restore legacy USB functions", write("$legacyUsb/functions", functions))
        }
        if (read("$legacyUsb/enable") != enabled) {
            checked("Restore legacy USB connection", write("$legacyUsb/enable", enabled))
        }
    }

    private fun releaseOlderMount(context: Context, state: MountStateStore.MountInfo) {
        val functionNames = setOf("mass_storage.0", "mass_storage.usb0", "msc.0")
        for (gadget in configFsRoots.flatMap(::children)) {
            for (function in children("$gadget/functions").filter { File(it).name in functionNames }) {
                val lun = listOf("$function/lun.${state.lun}", "$function/lun")
                    .firstOrNull { isBackingFile(read("$it/file"), state) } ?: continue
                save(context, state.copy(recoverUsb = true))
                checked("Disconnect the older USB mount",
                    "if [ -n \"$(cat ${quote("$gadget/UDC")})\" ]; then ${write("$gadget/UDC", "")}; fi")
                val target = output("readlink -f ${quote(function)}")
                for (link in children("$gadget/configs").flatMap(::children)) {
                    if (target != null && run("test -L ${quote(link)}").isSuccess &&
                        output("readlink -f ${quote(link)}") == target) {
                        checked("Remove the older mass-storage link", "rm ${quote(link)}")
                    }
                }
                checked("Release the older USB LUN", write("$lun/file", ""))
                restoreOlderUsb()
                return
            }
        }
        if (isBackingFile(read("$legacyLun/file"), state)) {
            save(context, state.copy(recoverUsb = true))
            checked("Disconnect the older legacy USB mount",
                write("$legacyUsb/enable", "0"), write("$legacyLun/file", ""))
            restoreOlderUsb()
        } else if (state.recoverUsb) {
            restoreOlderUsb()
        }
    }

    private fun restoreOlderUsb() {
        // Earlier versions did not save the original mode. Reapply Android's current policy.
        val normalFunctions = setOf("mtp", "ptp", "rndis", "midi", "ncm", "uvc")
        val functions = output("svc usb getFunctions 2>&1")
            ?: throw MountFailure("Could not read Android's USB functions.")
        val framework = functions.split(',').filter { it in normalFunctions }.joinToString(",")
        checked("Reset Android USB functions", "svc usb setFunctions", "sleep 1")
        if (framework.isNotEmpty()) {
            checked("Restore Android USB functions", "svc usb setFunctions ${quote(framework)}")
        }
    }

    private fun detachLoop(state: MountStateStore.MountInfo) {
        val loop = state.loopDevice
        if (!loopPath.matches(loop)) return
        val backing = loopBackingFile(loop) ?: return
        val expected = state.loopBackingFile ?: output("readlink -f ${quote(state.filePath)}")
        if (backing == state.filePath || backing == expected) {
            checked("Detach the loop device", "${findLosetup()} -d ${quote(loop)}")
        }
    }

    private fun loopBackingFile(loop: String): String? = read("/sys/block/${File(loop).name}/loop/backing_file")

    private fun isBackingFile(backing: String?, state: MountStateStore.MountInfo): Boolean {
        return !backing.isNullOrEmpty() && (backing == state.filePath || backing == state.loopDevice)
    }

    private fun findLosetup(): String {
        return listOf("losetup", "toybox losetup", "busybox losetup").firstOrNull {
            val result = run("$it --help")
            (result.out + result.err).any { line -> line.contains("usage:", ignoreCase = true) }
        } ?: throw MountFailure("No losetup binary found.")
    }

    private fun gadgetDirs(): List<String> =
        configFsRoots.flatMap(::children).filter { isDirectory("$it/configs") }

    private fun boundGadget(): String? =
        gadgetDirs().firstOrNull { !read("$it/UDC").isNullOrEmpty() }

    private fun lunPath(function: String, index: String): String =
        if (index == "0" && isDirectory("$function/lun")) "$function/lun" else "$function/lun.$index"

    private fun children(path: String): List<String> =
        output("ls -1 ${quote(path)}").orEmpty().lines().filter { it.isNotEmpty() }.map { "$path/$it" }

    private fun read(path: String): String? = output("cat ${quote(path)}")
    private fun isDirectory(path: String): Boolean = run("test -d ${quote(path)}").isSuccess

    private fun removeDirectory(path: String, optionalDefault: Boolean = false): String {
        val remove = "rmdir ${quote(path)}"
        return "if [ -d ${quote(path)} ]; then $remove${if (optionalDefault) " 2>/dev/null || true" else ""}; fi"
    }

    private fun write(path: String, value: String): String = "printf '%s\\n' ${quote(value)} > ${quote(path)}"
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    private fun run(command: String): Shell.Result = Shell.cmd(command).exec()

    private fun output(command: String): String? {
        val result = run(command)
        return if (result.isSuccess) result.out.joinToString("\n").trimEnd() else null
    }

    private fun checked(action: String, vararg commands: String) {
        val result = run(commands.joinToString(" && "))
        if (!result.isSuccess) {
            val detail = (result.err + result.out).joinToString("\n").trim()
            throw MountFailure(if (detail.isEmpty()) "$action failed." else "$action failed: $detail")
        }
    }

    private fun save(context: Context, state: MountStateStore.MountInfo) {
        if (!MountStateStore.save(context, state)) throw MountFailure("Could not save mount state.")
    }

    private class MountFailure(message: String) : Exception(message)
}
