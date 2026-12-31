package ru.translate.overlay.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.ui.text.style.TextOverflow
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** У корневой папки дерева SAF запрашиваем имя документа, а не список файлов. */
private fun displayName(context: Context, uri: Uri, zip: Boolean): String? {
    val document = if (zip) uri else DocumentsContract.buildDocumentUriUsingTree(
        uri, DocumentsContract.getTreeDocumentId(uri),
    )
    val column = OpenableColumns.DISPLAY_NAME
    return context.contentResolver.query(document, arrayOf(column), null, null, null)?.use {
        if (!it.moveToFirst()) return@use null
        it.getString(it.getColumnIndexOrThrow(column))?.trim()
            ?.takeIf { name -> name.isNotEmpty() && !name.contains("://") }
    }
}

@Composable
internal fun ModelSourcePicker(
    source: Uri?,
    zip: Boolean,
    enabled: Boolean,
    error: String?,
    approxMb: Int,
    tiny: Boolean,
    onFolder: () -> Unit,
    onZip: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val context = LocalContext.current
    var name by remember(source, zip) { mutableStateOf<String?>(null) }
    LaunchedEffect(source, zip) {
        if (source != null) {
            name = withContext(Dispatchers.IO) {
                runCatching { displayName(context, source, zip) }.getOrNull()
            }
        }
    }

    if (source!=null) {
        Text((if(zip)"ZIP" else "Папка") + " · " + (name ?: "На устройстве"),color=Accent,maxLines=2,overflow=TextOverflow.Ellipsis)
        Hint("Файлы будут загружены из выбранного набора. Программа не обращается к GitHub.")
        if (zip && !tiny && name?.contains("TinyASR-English", ignoreCase = true) == true)
            Hint("В этом архиве есть только модели для TinyASR. Для английского синхронного режима выберите English или Full.")
    } else {
        Hint("Выберите архив без распаковки или папку с моделями. По умолчанию недостающие файлы загружаются с GitHub.")
    }
    Hint("Для этого профиля нужно около $approxMb МБ.")
    if(error!=null) Hint(error,true)
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        SoftAction("Выбрать ZIP",Modifier.weight(1f),active=true,enabled=enabled,compact=true,onClick=onZip)
        SoftAction("Папка",Modifier.weight(1f),enabled=enabled,compact=true,onClick=onFolder)
    }
    if(source!=null) {
        SoftAction("Отключить источник",Modifier.fillMaxWidth(),enabled=enabled,onClick=onDisconnect)
        Hint("Уже подготовленные файлы останутся в приложении.")
    }
}
