package com.lala.clipboardbridge.sharing

/** What became of the items shared together, and how the user reads it. */
data class ShareTally(val photos: Int = 0, val files: Int = 0, val unreadable: Int = 0, val tooLarge: Int = 0,
    val notSaved: Int = 0, val outdatedMac: Int = 0, val copied: Boolean = false, val grouped: Boolean = true,
    val photosOnly: Boolean = false) {
    val sent get() = photos + files
    private val skipped get() = unreadable + tooLarge + notSaved + outdatedMac

    fun result(): String {
        if (photosOnly) return SharePolicy.photoResult(photos, unreadable, copied, grouped)
        if (sent == 0) return when (skipped) {
            outdatedMac -> "Mac 앱이 아직 파일을 받지 못해요. Mac의 ClipboardBridge를 업데이트해 주세요."
            tooLarge -> "파일은 하나에 1GB까지 보낼 수 있어요."
            notSaved -> "Mac에 저장하지 못했어요. Mac의 저장 공간을 확인하고 다시 공유해 주세요."
            unreadable -> "읽지 못해 보내지 못했어요. 파일을 다시 골라 공유해 주세요."
            else -> "보내지 못했어요. " + reasons().trim()
        }
        val what = when { files == 0 -> "사진 ${photos}장을"; photos == 0 -> "파일 ${files}개를"; else -> "사진 ${photos}장과 파일 ${files}개를" }
        val stored = if (files > 0) "파일은 Mac의 받은 파일 폴더에 있어요. " else ""
        val next = when { photos > 1 && !grouped -> "Mac의 공유 기록에서 볼 수 있어요."; !copied -> "Mac에서 ‘받은 내용 복사’를 눌러 주세요."; sent == 1 -> "Mac에서 바로 붙여넣으세요."; else -> "Mac에서 한 번에 붙여넣으세요." }
        return "$what 보냈어요. ${reasons()}$stored$next"
    }
    private fun reasons() = listOf(
        unreadable to "읽지 못해 뺐어요", tooLarge to "1GB가 넘어 뺐어요", notSaved to "Mac에 저장하지 못했어요",
        outdatedMac to "Mac 앱을 업데이트해야 보낼 수 있어요").filter { it.first > 0 }.joinToString("") { "${it.first}개는 ${it.second}. " }
}
