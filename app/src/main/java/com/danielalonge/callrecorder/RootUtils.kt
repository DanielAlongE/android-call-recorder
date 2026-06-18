package com.danielalonge.callrecorder

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Helpers for talking to the `su` binary on a rooted device.
 *
 * Why root is needed here: VOICE_UPLINK / VOICE_DOWNLINK (the audio sources that let us
 * capture the mic and the caller's voice as two independent streams) are gated behind the
 * signature-level android.permission.CAPTURE_AUDIO_OUTPUT permission. A normal app can never
 * hold that permission. On a rooted device we can try to grant it directly with `pm grant`;
 * on stricter ROMs/SELinux policies that still won't be enough and the app has to be installed
 * as a privileged system app (see README.md "Privileged install" section) for the audio policy
 * service to actually honor the grant.
 */
object RootUtils {

    private const val TAG = "RootUtils"

    data class RootCheckResult(
        val hasRoot: Boolean,
        val permissionGranted: Boolean,
        val message: String
    )

    /**
     * Result of trying to launch and talk to an `su` shell. Distinguishes "su ran but the
     * command inside it failed/was rejected" (we have [output], possibly with rejection text)
     * from "we never even got a root shell" (we have [launchError] instead) — those need very
     * different fixes, and collapsing them into a single null used to hide which one happened.
     */
    data class CommandResult(
        val success: Boolean,
        val output: String?,
        val launchError: String?,
        val suBinaryUsed: String?,
        val exitCode: Int? = null
    )

    // Tried in order. Plain "su" relies on the app process's PATH containing su's directory,
    // which isn't guaranteed — some Magisk/SuperSU setups only expose it at one of these
    // explicit locations for app-initiated exec() calls.
    private val SU_CANDIDATES = arrayOf(
        "su", "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su"
    )

    /** Returns true if `su` is present and grants us a root shell. */
    fun isDeviceRooted(): Boolean {
        val paths = arrayOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su",
            "/system/su", "/system/bin/.ext/.su", "/data/local/su",
            "/system/xbin/busybox"
        )
        if (paths.any { File(it).exists() }) return true
        return runAsRootInternal("id").success
    }

    /**
     * Runs a single shell command as root, returning stdout (trimmed) or null on failure.
     */
    fun runAsRoot(command: String): String? = runAsRootInternal(command).output

    /**
     * Runs a command as root using the `su -c "<command>"` single-shot form (via
     * ProcessBuilder), trying each candidate `su` binary location until one actually launches
     * and completes. This mirrors the invocation style used by libsu and most working root
     * helpers — passing the command as an argument to `su -c`, rather than opening an
     * interactive `su` shell and piping commands through its stdin. The stdin-piping approach
     * is the form that turned out not to reliably reach Magisk/SuperSU's grant prompt on the
     * device this was tested on; `-c` is the more universally supported path.
     *
     * Reports either the command's combined stdout+stderr (success means "we got a shell and
     * it ran the command", regardless of the command's own exit code — `pm grant` rejecting the
     * permission is still a successful su invocation), or — if no candidate could even be
     * started or none completed before timing out — a [CommandResult.launchError] describing
     * why, so the UI can tell "su never started" apart from "su ran but pm rejected the
     * command."
     */
    private fun runAsRootInternal(command: String, timeoutSeconds: Long = 20): CommandResult {
        val launchErrors = mutableListOf<String>()

        for (suPath in SU_CANDIDATES) {
            var process: Process? = null
            try {
                process = ProcessBuilder(suPath, "-c", command)
                    .redirectErrorStream(true)
                    .start()
                val p = process

                val output = p.inputStream.bufferedReader().use { it.readText().trim() }
                val completed = p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                if (!completed) {
                    p.destroyForcibly()
                    launchErrors.add("$suPath: timed out after ${timeoutSeconds}s waiting for su")
                    continue
                }

                val exitCode = p.exitValue()
                Log.i(TAG, "su candidate '$suPath' ran (exit=$exitCode) for: $command")
                return CommandResult(true, output, null, suPath, exitCode)
            } catch (e: Exception) {
                Log.w(TAG, "su candidate '$suPath' failed to launch for: $command", e)
                launchErrors.add("$suPath: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                process?.destroy()
            }
        }

        val errorSummary = launchErrors.joinToString("; ")
        Log.w(TAG, "All su candidates failed for '$command': $errorSummary")
        return CommandResult(false, null, errorSummary, null, null)
    }

    data class GrantAttemptResult(
        val granted: Boolean,
        val rawOutput: String?,
        val launchError: String?,
        val exitCode: Int?
    )

    /**
     * Attempts to grant CAPTURE_AUDIO_OUTPUT to this app via `pm grant`.
     *
     * IMPORTANT CAVEAT: `pm grant` only works for "runtime" (dangerous-protection-level)
     * permissions. CAPTURE_AUDIO_OUTPUT is a *signature*-protection-level permission, and
     * PackageManagerService rejects grant attempts for non-runtime permissions with a
     * SecurityException regardless of caller privilege — root included. So on stock AOSP
     * permission-enforcement logic, this call is expected to fail every time, and the failure
     * text (captured below) will typically say something like "...is not a changeable
     * permission type". This method still attempts it because a few custom ROMs relax that
     * check, but on most devices the only real path is the priv-app/system-whitelist install
     * described in README.md — `pm grant` alone cannot get you there.
     *
     * If [GrantAttemptResult.launchError] is non-null instead of [GrantAttemptResult.rawOutput],
     * the problem is more fundamental: we never got a root shell at all (no candidate `su`
     * binary launched), so no request would ever have reached Magisk/SuperSU's UI for you to
     * approve.
     */
    fun grantCaptureAudioOutput(context: Context): GrantAttemptResult {
        val pkg = context.packageName
        val result = runAsRootInternal("pm grant $pkg android.permission.CAPTURE_AUDIO_OUTPUT")
        val granted = hasCaptureAudioOutputPermission(context)
        return GrantAttemptResult(granted, result.output, result.launchError, result.exitCode)
    }

    fun hasCaptureAudioOutputPermission(context: Context): Boolean {
        return try {
            val pm = context.packageManager
            val info = pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
            val granted = info.requestedPermissions?.zip(
                info.requestedPermissionsFlags?.toTypedArray() ?: emptyArray()
            )?.any {
                it.first == "android.permission.CAPTURE_AUDIO_OUTPUT" &&
                    (it.second.toInt() and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
            } ?: false
            granted
        } catch (e: Exception) {
            Log.w(TAG, "Could not query permission state", e)
            false
        }
    }

    /** Ensures the output directory exists, using root to create/chmod it if a plain mkdir fails. */
    fun ensureDirectoryWritable(path: String): Boolean {
        val dir = File(path)
        if (dir.exists() && dir.canWrite()) return true
        if (dir.mkdirs() && dir.canWrite()) return true
        // Fall back to root for paths outside normal app/external storage access.
        runAsRootInternal("mkdir -p \"$path\" && chmod 777 \"$path\"")
        return dir.exists() && dir.canWrite()
    }

    /**
     * Convenience check combining root availability and the audio capture permission,
     * used by the UI to show a single status line to the user.
     */
    fun checkStatus(context: Context): RootCheckResult {
        val rooted = isDeviceRooted()
        if (!rooted) {
            return RootCheckResult(false, false, "Device does not appear to be rooted (no su found).")
        }
        val granted = hasCaptureAudioOutputPermission(context)
        val msg = if (granted) {
            "Root available, CAPTURE_AUDIO_OUTPUT granted. VOICE_UPLINK/VOICE_DOWNLINK should work."
        } else {
            val shellCheck = runAsRootInternal("id")
            if (!shellCheck.success) {
                "su binaries were found on disk, but `su -c \"id\"` could not actually get a root " +
                    "shell from any candidate (${shellCheck.launchError}). That means no request " +
                    "ever reaches Magisk/SuperSU for you to approve — this is a different problem " +
                    "than the permission rejection below, and needs to be fixed first (check that " +
                    "this app is allowed root access in your superuser manager's app list)."
            } else {
                "Root shell confirmed (su -c \"id\" exit=${shellCheck.exitCode}), but " +
                    "CAPTURE_AUDIO_OUTPUT is not granted. This is a signature-level permission — " +
                    "`pm grant` can't assign it even as root (Android rejects grant attempts for " +
                    "non-runtime permissions outright). The button will still try, but expect it to " +
                    "report a rejection. The real fix is installing as a priv-app with the " +
                    "permission whitelisted (see README \"Privileged install\"), or testing whether " +
                    "this ROM's audio HAL enforces the check at all by just trying a real call."
            }
        }
        return RootCheckResult(true, granted, msg)
    }
}
