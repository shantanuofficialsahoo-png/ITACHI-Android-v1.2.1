package com.itachi.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itachi.android.system.PermissionHelper
import com.itachi.android.system.PermissionStatus

/**
 * Unified holographic Permissions & App Control Center.
 * Lets the user grant every runtime + special Android permission in one place.
 */
@Composable
fun PermissionsScreen(
    status: PermissionStatus,
    deepFocus: Boolean,
    onRequestAllRuntime: () -> Unit,
    onContinue: () -> Unit
) {
    val ctx = LocalContext.current
    val accent = ItachiColors.accent(deepFocus)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ItachiColors.Ground)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = ItachiColors.Ice,
                    modifier = Modifier
                        .size(28.dp)
                        .clickable { onContinue() }
                        .padding(4.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        "Permissions & Control",
                        fontFamily = OxaniumFont,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        color = ItachiColors.Ice
                    )
                    Text(
                        "${status.essentialGrantedCount}/${status.totalCount} active",
                        fontFamily = OxaniumFont,
                        fontSize = 11.sp,
                        color = accent
                    )
                }
            }
            Icon(Icons.Rounded.Shield, contentDescription = null, tint = accent, modifier = Modifier.size(24.dp))
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "ভয়েস কমান্ড ও অন্য অ্যাপ কন্ট্রোল করার জন্য নিচের পারমিশনগুলো অন করে দিন। (Enable these permissions so ITACHI can hear you and control your apps.)",
                fontFamily = AnekFont,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = ItachiColors.Mist
            )

            // One-tap button for all runtime permissions
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (status.allRuntimeGranted) ItachiColors.Verified.copy(alpha = 0.16f) else accent)
                    .border(
                        1.dp,
                        if (status.allRuntimeGranted) ItachiColors.Verified else accent,
                        RoundedCornerShape(8.dp)
                    )
                    .clickable {
                        if (!status.allRuntimeGranted) onRequestAllRuntime()
                        else PermissionHelper.openAppDetails(ctx)
                    }
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (status.allRuntimeGranted) "ALL BASIC PERMISSIONS GRANTED"
                    else "GRANT VOICE, CAMERA, CALL & NOTIFY",
                    fontFamily = OxaniumFont,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    color = if (status.allRuntimeGranted) ItachiColors.Verified else ItachiColors.Ground
                )
            }

            Spacer(Modifier.height(4.dp))
            Text("BASIC RUNTIME", fontFamily = OxaniumFont, fontSize = 10.sp, letterSpacing = 1.2.sp, color = ItachiColors.Dim)

            PermissionCard(
                icon = Icons.Rounded.Mic,
                title = "Microphone (Voice Commands)",
                desc = "বাংলা, English ও হিন্দিতে ভয়েস কমান্ড নেওয়ার জন্য",
                granted = status.micGranted,
                accent = accent,
                onClick = onRequestAllRuntime
            )
            PermissionCard(
                icon = Icons.Rounded.Notifications,
                title = "Notifications",
                desc = "রিমাইন্ডার ও অ্যালার্ট দেখানোর জন্য",
                granted = status.notificationsGranted,
                accent = accent,
                onClick = onRequestAllRuntime
            )
            PermissionCard(
                icon = Icons.Rounded.FlashlightOn,
                title = "Camera (Flashlight)",
                desc = "টর্চলাইট অন/অফ করার জন্য",
                granted = status.cameraGranted,
                accent = accent,
                onClick = onRequestAllRuntime
            )
            PermissionCard(
                icon = Icons.Rounded.Call,
                title = "Phone Call",
                desc = "ডায়ালার ও কল কন্ট্রোল করার জন্য",
                granted = status.callGranted,
                accent = accent,
                onClick = onRequestAllRuntime
            )

            Spacer(Modifier.height(6.dp))
            Text("APP CONTROL & BACKGROUND", fontFamily = OxaniumFont, fontSize = 10.sp, letterSpacing = 1.2.sp, color = ItachiColors.Dim)

            PermissionCard(
                icon = Icons.Rounded.TouchApp,
                title = "ITACHI Screen Hands (Accessibility)",
                desc = "অন্য অ্যাপ কন্ট্রোল, বাটন ক্লিক, স্ক্রল, Home/Back/Screenshot-এর জন্য চালু করুন",
                granted = status.accessibilityEnabled,
                accent = ItachiColors.Gold,
                onClick = { PermissionHelper.openAccessibilitySettings(ctx) }
            )
            PermissionCard(
                icon = Icons.Rounded.Layers,
                title = "Display Over Other Apps",
                desc = "অন্য অ্যাপের ওপর থেকে অ্যাসিস্ট্যান্ট চালু করার জন্য",
                granted = status.overlayGranted,
                accent = accent,
                onClick = { PermissionHelper.openOverlaySettings(ctx) }
            )
            PermissionCard(
                icon = Icons.Rounded.Alarm,
                title = "Exact Alarms & Reminders",
                desc = "ঠিক সময়ে রিমাইন্ডার বাজানোর জন্য",
                granted = status.exactAlarmGranted,
                accent = accent,
                onClick = { PermissionHelper.openExactAlarmSettings(ctx) }
            )
            PermissionCard(
                icon = Icons.Rounded.BatteryChargingFull,
                title = "Unrestricted Battery",
                desc = "ব্যাকগ্রাউন্ডে ITACHI বন্ধ না হওয়ার জন্য",
                granted = status.batteryUnrestricted,
                accent = accent,
                onClick = { PermissionHelper.openBatteryOptimizationSettings(ctx) }
            )

            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .border(1.dp, accent.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                    .clickable { onContinue() }
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("CONTINUE TO COCKPIT", fontFamily = OxaniumFont, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = accent)
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun PermissionCard(
    icon: ImageVector,
    title: String,
    desc: String,
    granted: Boolean,
    accent: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF0E1520))
            .border(
                1.dp,
                if (granted) ItachiColors.Verified.copy(alpha = 0.55f) else accent.copy(alpha = 0.45f),
                RoundedCornerShape(10.dp)
            )
            .clickable { onClick() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = title,
            tint = if (granted) ItachiColors.Verified else accent,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontFamily = AnekFont, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = ItachiColors.Ice)
            Text(desc, fontFamily = AnekFont, fontSize = 12.sp, color = ItachiColors.Mist)
        }
        Spacer(Modifier.width(8.dp))
        if (granted) {
            Icon(Icons.Rounded.CheckCircle, contentDescription = "Granted", tint = ItachiColors.Verified, modifier = Modifier.size(20.dp))
        } else {
            Text("ENABLE", fontFamily = OxaniumFont, fontWeight = FontWeight.Bold, fontSize = 10.sp, color = accent)
        }
    }
}
