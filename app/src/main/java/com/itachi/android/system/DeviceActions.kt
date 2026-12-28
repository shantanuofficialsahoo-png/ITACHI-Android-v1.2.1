package com.itachi.android.system

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.itachi.android.core.Outcome
import java.net.URLEncoder

/**
 * Android device hands: opens apps (with Bengali/Hindi/English aliases), web pages, searches,
 * alarms, timers, dialer, SMS drafts, media playback, volume, flashlight, system settings,
 * and Accessibility global navigation / screen control.
 */
class DeviceActions(private val context: Context) {

    private val aliases: Map<String, String> = mapOf(
        // Bengali
        "হোয়াটসঅ্যাপ" to "whatsapp",
        "হোয়াটসঅ্যাপ" to "whatsapp",
        "ইউটিউব" to "youtube",
        "ক্রোম" to "chrome",
        "ব্রাউজার" to "chrome",
        "ক্যামেরা" to "camera",
        "ফোন" to "phone",
        "কল" to "phone",
        "মেসেজ" to "messages",
        "এসএমএস" to "messages",
        "গ্যালারি" to "gallery",
        "ফটো" to "photos",
        "ইনস্টাগ্রাম" to "instagram",
        "ফেসবুক" to "facebook",
        "টেলিগ্রাম" to "telegram",
        "ম্যাপ" to "maps",
        "ম্যাপস" to "maps",
        "ক্যালকুলেটর" to "calculator",
        "ক্লক" to "clock",
        "অ্যালার্ম" to "clock",
        "জিমেইল" to "gmail",
        "প্লে স্টোর" to "play store",
        "স্পটিফাই" to "spotify",
        "ফাইল" to "files",
        "সেটিংস" to "settings",
        // Hindi
        "व्हाट्सएप" to "whatsapp",
        "यूट्यूब" to "youtube",
        "कैमरा" to "camera",
        "फ़ोन" to "phone",
        "फोन" to "phone",
        "गैलरी" to "gallery",
        "इंस्टाग्राम" to "instagram",
        "फेसबुक" to "facebook",
        "मैप" to "maps",
        "कैलकुलेटर" to "calculator",
        "सेटिंग्स" to "settings"
    )

    fun openApp(rawQuery: String): Outcome {
        val cleaned = rawQuery.trim().lowercase()
        val q = aliases[cleaned] ?: cleaned

        // Native system shortcuts for rock-solid reliability across OEMs
        when (q) {
            "settings", "setting" -> return openSystemSettings("settings")
            "wifi", "wi-fi" -> return openSystemSettings("wifi")
            "bluetooth" -> return openSystemSettings("bluetooth")
            "camera" -> {
                val i = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching {
                    context.startActivity(i)
                    return Outcome(true, "Opened Camera.", verified = true)
                }
            }
            "phone", "dialer" -> {
                val i = Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching {
                    context.startActivity(i)
                    return Outcome(true, "Opened Phone.", verified = true)
                }
            }
            "clock", "alarm" -> {
                val i = Intent(AlarmClock.ACTION_SHOW_ALARMS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching {
                    context.startActivity(i)
                    return Outcome(true, "Opened Clock.", verified = true)
                }
            }
        }

        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)

        val exact = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase() == q
        }
        val pkgMatch = exact ?: apps.firstOrNull {
            it.activityInfo.packageName.lowercase().contains(q)
        }
        val partial = pkgMatch ?: apps.firstOrNull {
            val label = it.loadLabel(pm).toString().lowercase()
            label.contains(q) || q.contains(label)
        } ?: return Outcome(false, "I couldn't find an installed app matching \"$rawQuery\".")

        val pkg = partial.activityInfo.packageName
        val label = partial.loadLabel(pm).toString()
        val launch = pm.getLaunchIntentForPackage(pkg)
            ?: return Outcome(false, "$label cannot be launched directly.")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return Outcome(true, "Opened $label.", verified = true)
    }

    fun openUrl(rawUrl: String): Outcome {
        val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
        return Outcome(true, "Opened $url.", verified = true)
    }

    fun searchWeb(query: String, where: String = "google"): Outcome {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        val url = if (where.contains("you", ignoreCase = true)) {
            "https://www.youtube.com/results?search_query=$enc"
        } else {
            "https://www.google.com/search?q=$enc"
        }
        return openUrl(url)
    }

    fun setTorch(on: Boolean): Outcome {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return Outcome(false, "This device has no flashlight available.")
        return runCatching {
            cm.setTorchMode(cameraId, on)
            Outcome(true, if (on) "Flashlight turned on." else "Flashlight turned off.", verified = true)
        }.getOrElse {
            Outcome(false, "Could not toggle flashlight. Grant Camera permission first.")
        }
    }

    fun adjustVolume(op: String): Outcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (op.lowercase()) {
            "up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            "unmute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            else -> return Outcome(false, "Unknown volume operation: $op")
        }
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return Outcome(true, "Media volume is now ${(cur * 100) / max}%.", verified = true)
    }

    fun setVolumePercent(percent: Int): Outcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = ((percent.coerceIn(0, 100) / 100f) * max).toInt()
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        return Outcome(true, "Media volume set to ${percent.coerceIn(0, 100)}%.", verified = true)
    }

    fun mediaKey(op: String): Outcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val key = when (op.lowercase()) {
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        return Outcome(true, "Sent media $op.", verified = true)
    }

    fun setAlarm(hour: Int, minute: Int, label: String): Outcome {
        val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
        return Outcome(true, String.format("Alarm requested for %02d:%02d (%s).", hour, minute, label), verified = true)
    }

    fun setTimer(seconds: Int, label: String): Outcome {
        val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
        return Outcome(true, "Timer set for $seconds seconds.", verified = true)
    }

    fun openDialer(number: String): Outcome {
        val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number.trim())}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
        return Outcome(true, "Opened dialer for $number.", verified = true)
    }

    fun draftSms(number: String, body: String): Outcome {
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number.trim())}")).apply {
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
        return Outcome(true, "Prepared SMS draft to $number.", verified = true)
    }

    fun sendSmsDirect(number: String, body: String): Outcome {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return draftSms(number, body)
        }
        return runCatching {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            smsManager.sendTextMessage(number.trim(), null, body, null, null)
            Outcome(true, "SMS sent to $number.", verified = true)
        }.getOrElse { err ->
            Outcome(false, "Could not send SMS: ${err.message ?: "error"}")
        }
    }

    fun placeCallDirect(number: String): Outcome {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            return openDialer(number)
        }
        return runCatching {
            val i = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(number.trim())}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            Outcome(true, "Calling $number…", verified = true)
        }.getOrElse {
            openDialer(number)
        }
    }

    @SuppressLint("MissingPermission")
    fun answerIncomingCall(): Outcome {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return Outcome(false, "Grant Phone Call permission to answer incoming calls.")
        }
        return runCatching {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            tm.acceptRingingCall()
            Outcome(true, "Answered incoming call.", verified = true)
        }.getOrElse { err ->
            Outcome(false, "Could not answer call: ${err.message ?: "no ringing call"}")
        }
    }

    @SuppressLint("MissingPermission")
    fun endCurrentCall(): Outcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return Outcome(false, "Ending calls requires Android 9+.")
        }
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return Outcome(false, "Grant Phone Call permission to end calls.")
        }
        return runCatching {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            val ok = tm.endCall()
            Outcome(ok, if (ok) "Call ended." else "No active call found.", verified = ok)
        }.getOrElse { err ->
            Outcome(false, "Could not end call: ${err.message ?: "error"}")
        }
    }

    fun openWhatsAppMessage(phoneOrEmpty: String, message: String): Outcome {
        val digits = phoneOrEmpty.replace(Regex("[^0-9+]"), "")
        val enc = URLEncoder.encode(message, "UTF-8")
        val uri = if (digits.isNotEmpty()) {
            Uri.parse("https://wa.me/${digits.removePrefix("+")}?text=$enc")
        } else {
            Uri.parse("https://api.whatsapp.com/send?text=$enc")
        }
        val i = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(i)
            Outcome(true, "Opened WhatsApp message ready to send.", verified = true)
        }.getOrElse {
            Outcome(false, "WhatsApp is not installed or could not open.")
        }
    }

    fun composeEmail(to: String, subject: String, body: String): Outcome {
        val uri = Uri.parse("mailto:${Uri.encode(to.trim())}")
        val i = Intent(Intent.ACTION_SENDTO, uri).apply {
            putExtra(Intent.EXTRA_EMAIL, arrayOf(to.trim()))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(i)
            Outcome(true, "Opened email to $to ready to send.", verified = true)
        }.getOrElse {
            Outcome(false, "No email app found on this device.")
        }
    }

    fun openSystemSettings(section: String): Outcome {
        val action = when (section.lowercase()) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val i = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        context.startActivity(i)
        return Outcome(true, "Opened $section settings.", verified = true)
    }

    // Accessibility-backed global app control
    private fun needHands(): ItachiAccessibilityService? = ItachiAccessibilityService.instance

    fun pressHome(): Outcome {
        val svc = needHands()
            ?: return Outcome(false, "Enable ITACHI Screen Hands in Permissions to control Home/Back/Apps.")
        return Outcome(svc.goHome(), "Went to Home screen.", verified = true)
    }

    fun pressBack(): Outcome {
        val svc = needHands()
            ?: return Outcome(false, "Enable ITACHI Screen Hands in Permissions to press Back.")
        return Outcome(svc.goBack(), "Pressed Back.", verified = true)
    }

    fun openRecents(): Outcome {
        val svc = needHands()
            ?: return Outcome(false, "Enable ITACHI Screen Hands in Permissions to open Recents.")
        return Outcome(svc.openRecents(), "Opened recent apps.", verified = true)
    }

    fun openNotifications(): Outcome {
        val svc = needHands()
            ?: return Outcome(false, "Enable ITACHI Screen Hands in Permissions to pull down notifications.")
        return Outcome(svc.openNotifications(), "Opened notifications.", verified = true)
    }

    fun takeScreenshot(): Outcome {
        val svc = needHands()
            ?: return Outcome(false, "Enable ITACHI Screen Hands in Permissions to take screenshots.")
        val ok = svc.takeScreenshot()
        return Outcome(ok, if (ok) "Screenshot captured." else "Screenshot requires Android 9+.", verified = ok)
    }

    fun lockScreen(): Outcome {
        val svc = needHands()
            ?: return Outcome(false, "Enable ITACHI Screen Hands in Permissions to lock the screen.")
        val ok = svc.lockScreen()
        return Outcome(ok, if (ok) "Screen locked." else "Lock screen requires Android 9+.", verified = ok)
    }

    fun scrollScreen(forward: Boolean): Outcome {
        val svc = needHands()
            ?: return Outcome(false, "Enable ITACHI Screen Hands in Permissions to scroll apps.")
        val ok = svc.scroll(forward)
        return Outcome(ok, if (ok) "Scrolled ${if (forward) "down" else "up"}." else "Nothing scrollable on screen.", verified = ok)
    }

    fun tapOnScreen(label: String): Outcome {
        val svc = needHands()
            ?: return Outcome(false, "Enable ITACHI Screen Hands in Permissions to tap buttons.")
        val ok = svc.pressLabel(label)
        return Outcome(ok, if (ok) "Tapped \"$label\"." else "Could not find \"$label\" on screen.", verified = ok)
    }
}
