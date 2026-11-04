package com.lala.clipboardbridge

import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lala.clipboardbridge.capture.ScreenshotPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScopeTest {
    @Test fun optionalImagePermissionDoesNotExpandToVideoAllFilesOrScreenCapture() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        val declared = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions?.toSet().orEmpty()
        assertTrue(declared.contains("android.permission.READ_MEDIA_IMAGES"))
        assertTrue(declared.contains("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"))
        for (permission in listOf("READ_MEDIA_VIDEO", "READ_EXTERNAL_STORAGE",
            "MANAGE_EXTERNAL_STORAGE", "DETECT_SCREEN_CAPTURE"))
            assertFalse(declared.contains("android.permission.$permission"))
    }
    @Test fun treeGrantValidationRejectsBroadFoldersAndOtherAuthorities() {
        fun tree(authority: String, id: String) = DocumentsContract.buildTreeDocumentUri(authority, id)
        assertTrue(ScreenshotPreferences.validFolder(tree("com.android.externalstorage.documents", "primary:DCIM/Screenshots")))
        assertTrue(ScreenshotPreferences.validFolder(tree("com.android.externalstorage.documents", "primary:Pictures/Screenshots")))
        assertFalse(ScreenshotPreferences.validFolder(tree("com.android.externalstorage.documents", "primary:DCIM")))
        assertFalse(ScreenshotPreferences.validFolder(tree("other.provider", "primary:DCIM/Screenshots")))
        assertFalse(ScreenshotPreferences.validFolder(Uri.parse("file:///sdcard/DCIM/Screenshots")))
        assertFalse(ScreenshotPreferences.validFolder(Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADCIM%2FScreenshots")))
    }
}
