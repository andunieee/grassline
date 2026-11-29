package net.grassline.app

import android.content.Context
import java.io.File

/** Where session [id] keeps the message being typed and not sent yet, so it is there when the chat is opened again. */
private fun draftFile(context: Context, id: String) = File(context.filesDir, "drafts/$id.txt")

fun loadDraft(context: Context, id: String): String =
    runCatching { draftFile(context, id).readText() }.getOrDefault("")

/** Keeps [text] as session [id]'s draft; a blank one is dropped. */
fun saveDraft(context: Context, id: String, text: String) {
    val file = draftFile(context, id)
    runCatching {
        if (text.isBlank()) {
            file.delete()
        } else {
            file.parentFile?.mkdirs()
            // Written beside it and moved in, so a phone that stops halfway keeps the last one whole.
            val next = File(file.parentFile, "${file.name}.new")
            next.writeText(text)
            next.renameTo(file)
        }
    }
}

/** Whether session [id] has a message typed and not sent. */
fun draftHeld(context: Context, id: String): Boolean = draftFile(context, id).exists()

fun deleteDraft(context: Context, id: String) {
    draftFile(context, id).delete()
}
