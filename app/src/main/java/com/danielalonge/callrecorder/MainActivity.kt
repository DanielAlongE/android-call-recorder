package com.danielalonge.callrecorder

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.danielalonge.callrecorder.databinding.ActivityMainBinding
import java.io.File
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            startRecordingService()
        } else {
            binding.switchServiceActive.isChecked = false
            prefs.serviceEnabled = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)

        bindState()
        bindActions()
        binding.textRootStatus.text = "Checking…"
        refreshRootStatus()
    }

    private fun bindState() {
        binding.switchServiceActive.isChecked = prefs.serviceEnabled
        binding.editRecordLocation.setText(prefs.recordLocation)
        when (prefs.recordMode) {
            PrefsManager.RecordMode.SINGLE_MIXED -> binding.radioSingle.isChecked = true
            PrefsManager.RecordMode.SPLIT_TWO_FILES -> binding.radioSplit.isChecked = true
        }
    }

    private fun bindActions() {
        binding.switchServiceActive.setOnCheckedChangeListener { _, isChecked ->
            prefs.serviceEnabled = isChecked
            if (isChecked) {
                ensurePermissionsThenStart()
            } else {
                stopRecordingService()
            }
        }

        binding.editRecordLocation.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val path = binding.editRecordLocation.text.toString().ifBlank {
                    PrefsManager.DEFAULT_RECORD_LOCATION
                }
                prefs.recordLocation = path
            }
        }

        binding.buttonBrowse.setOnClickListener { showDirectoryPicker() }

        binding.radioGroupMode.setOnCheckedChangeListener { _, checkedId ->
            prefs.recordMode = if (checkedId == binding.radioSplit.id) {
                PrefsManager.RecordMode.SPLIT_TWO_FILES
            } else {
                PrefsManager.RecordMode.SINGLE_MIXED
            }
        }

        binding.buttonCheckRoot.setOnClickListener {
            binding.buttonCheckRoot.isEnabled = false
            binding.textRootStatus.text = "Requesting root grant… (approve the su prompt if one appears)"
            thread(name = "RootGrant") {
                val attempt = RootUtils.grantCaptureAudioOutput(this)
                val status = RootUtils.checkStatus(this)
                runOnUiThread {
                    binding.textRootStatus.text = if (attempt.granted) {
                        status.message
                    } else {
                        // Show whichever diagnostic we actually have: a launch error means we
                        // never got a root shell at all (no prompt could have appeared); raw
                        // output means su ran but `pm grant` itself was rejected.
                        buildString {
                            append(status.message)
                            if (!attempt.launchError.isNullOrBlank()) {
                                append("\n\nCould not get a root shell: ").append(attempt.launchError)
                            } else {
                                append("\n\npm grant exit code: ").append(attempt.exitCode ?: -1)
                                if (!attempt.rawOutput.isNullOrBlank()) {
                                    append("\npm grant said: ").append(attempt.rawOutput)
                                }
                            }
                        }
                    }
                    binding.buttonCheckRoot.isEnabled = true
                }
            }
        }
    }

    /**
     * Shells out to `su` to check root/permission status, so it must never run on the main
     * thread: the first `su` call on a device blocks on the Magisk/SuperSU grant dialog, and
     * doing that synchronously in onCreate is what causes the app to appear stuck on a blank
     * screen at launch.
     */
    private fun refreshRootStatus() {
        thread(name = "RootStatusCheck") {
            val status = RootUtils.checkStatus(this)
            runOnUiThread {
                binding.textRootStatus.text = status.message
            }
        }
    }

    private fun ensurePermissionsThenStart() {
        val needed = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startRecordingService()
        } else {
            requestPermissions.launch(missing.toTypedArray())
        }
    }

    private fun startRecordingService() {
        // ensureDirectoryWritable() can fall back to `su mkdir`, which blocks on a root-grant
        // prompt the first time — keep it off the main thread for the same reason as
        // refreshRootStatus() above.
        thread(name = "EnsureRecordDir") {
            RootUtils.ensureDirectoryWritable(prefs.recordLocation)
            runOnUiThread { launchRecordingServiceIntent() }
        }
    }

    private fun launchRecordingServiceIntent() {
        val intent = Intent(this, CallRecordingService::class.java).apply {
            action = CallRecordingService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopRecordingService() {
        val intent = Intent(this, CallRecordingService::class.java).apply {
            action = CallRecordingService.ACTION_STOP
        }
        startService(intent)
    }

    /**
     * Minimal directory browser: lists subdirectories of the current path in a dialog,
     * lets the user descend, go up, or pick the directory currently shown. Good enough for
     * choosing a recordings folder on local/rooted storage without pulling in SAF.
     */
    private fun showDirectoryPicker(startPath: String = prefs.recordLocation) {
        val current = File(startPath).let { if (it.exists() && it.isDirectory) it else File("/sdcard") }
        val children = current.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: emptyList()

        val entries = mutableListOf("[Select this folder: ${current.absolutePath}]")
        if (current.parentFile != null) entries.add(0, "..")
        entries.addAll(children.map { it.name })

        AlertDialog.Builder(this)
            .setTitle(current.absolutePath)
            .setItems(entries.toTypedArray()) { _, index ->
                val choice = entries[index]
                when {
                    choice.startsWith("[Select this folder") -> {
                        binding.editRecordLocation.setText(current.absolutePath)
                        prefs.recordLocation = current.absolutePath
                    }
                    choice == ".." -> showDirectoryPicker(current.parentFile?.absolutePath ?: "/sdcard")
                    else -> showDirectoryPicker(File(current, choice).absolutePath)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
