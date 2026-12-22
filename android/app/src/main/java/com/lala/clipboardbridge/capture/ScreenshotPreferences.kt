package com.lala.clipboardbridge.capture

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class ScreenshotPreferences(private val context: Context) {
    private val store = context.getSharedPreferences("clipboardbridge.screenshots", Context.MODE_PRIVATE)
    var enabled by mutableStateOf(store.getBoolean("enabled", false)); private set
    var folder by mutableStateOf(store.getString("folder", null)?.let(Uri::parse)); private set
    var allImages by mutableStateOf(store.getBoolean("allImages", false)); private set
    var status by mutableStateOf("캡처 폴더를 한 번만 선택해 주세요."); private set
    var revision = 0L; private set
    var onChange: (() -> Unit)? = null
    fun message(value: String) { status = value }
    fun updateEnabled(value: Boolean) {
        val edit = store.edit(); edit.putBoolean("enabled", value)
        if (!edit.commit()) { message("자동 보내기 설정을 저장하지 못했어요."); return }
        enabled = value; revision++
        message(if (value) "고속 연결되면 그때부터 새 이미지를 보내요." else "자동 보내기가 꺼져 있어요.")
        onChange?.invoke()
    }
    fun select(uri: Uri): Boolean {
        require(validFolder(uri))
        val edit = store.edit(); edit.putString("folder", uri.toString()).putBoolean("enabled", true).putBoolean("allImages", false)
        if (!edit.commit()) { message("폴더 설정을 저장하지 못했어요."); return false }
        folder = uri; allImages = false; enabled = true; revision++; onChange?.invoke()
        return true
    }
    fun selectAllImages(): Boolean {
        if (!hasFullImageAccess()) return false
        val edit = store.edit(); edit.putBoolean("allImages", true).putBoolean("enabled", true)
        if (!edit.commit()) { message("사진 자동 보내기 설정을 저장하지 못했어요."); return false }
        allImages = true; enabled = true; revision++; onChange?.invoke()
        return true
    }
    fun hasFullImageAccess() = Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
    fun hasReadGrant() = if (allImages) hasFullImageAccess() else hasFolderGrant()
    fun hasFolderGrant(): Boolean = try { folder?.let { selected ->
        context.contentResolver.persistedUriPermissions.any { it.uri == selected && it.isReadPermission }
    } ?: false } catch (_: RuntimeException) { false }

    companion object {
        fun validFolder(uri: Uri): Boolean = try {
            uri.scheme == "content" && uri.toString().length <= 4096 && DocumentsContract.isTreeUri(uri) &&
                ScreenshotSelection.validTree(uri.authority, DocumentsContract.getTreeDocumentId(uri))
        } catch (_: RuntimeException) { false }
    }
}
