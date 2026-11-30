package com.example.floatstudy

import android.content.Context
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.Looper

/**
 * Pendeteksi kamera dan mikrofon yang sedang dipakai aplikasi lain, tanpa izin khusus.
 *
 * - Kamera: CameraManager memberi tahu saat kamera menjadi "tidak tersedia" (sedang dipakai).
 * - Mikrofon: AudioManager memberi tahu daftar rekaman aktif di perangkat.
 * Tidak bisa tahu aplikasi mana yang memakai. Perekaman layar tidak bisa dideteksi (Android tidak menyediakan caranya).
 * ownBusy: true bila flooww sendiri sedang memakai kamera atau mikrofon, supaya tidak memicu peringatan.
 */
class RecWatch(private val c: Context, private val ownBusy: () -> Boolean, private val onChange: (Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val cm = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val camBusy = HashSet<String>()
    private var micBusy = false
    private var started = false
    private var last = false

    private val camCb = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            camBusy.add(cameraId)
            push()
        }

        override fun onCameraAvailable(cameraId: String) {
            camBusy.remove(cameraId)
            push()
        }
    }

    private val micCb = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            micBusy = !configs.isNullOrEmpty()
            push()
        }
    }

    fun start() {
        if (started) return
        started = true
        try {
            cm.registerAvailabilityCallback(camCb, main)
        } catch (e: Exception) {
            Diag.add(c, "RecWatch kamera gagal: ${e.javaClass.simpleName}")
        }
        try {
            am.registerAudioRecordingCallback(micCb, main)
            micBusy = am.activeRecordingConfigurations.isNotEmpty()
        } catch (e: Exception) {
            Diag.add(c, "RecWatch mikrofon gagal: ${e.javaClass.simpleName}")
        }
        push()
    }

    fun stop() {
        if (!started) return
        started = false
        try {
            cm.unregisterAvailabilityCallback(camCb)
        } catch (e: Exception) {
        }
        try {
            am.unregisterAudioRecordingCallback(micCb)
        } catch (e: Exception) {
        }
        camBusy.clear()
        micBusy = false
        if (last) {
            last = false
            onChange(false)
        }
    }

    /** Hitung ulang, mis. setelah kamera flooww sendiri ditutup. */
    fun push() {
        if (!started) return
        val a = (camBusy.isNotEmpty() || micBusy) && !ownBusy()
        if (a != last) {
            last = a
            onChange(a)
        }
    }
}
