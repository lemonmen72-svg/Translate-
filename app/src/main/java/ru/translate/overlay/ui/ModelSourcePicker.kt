package ru.translate.overlay.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text("Источник моделей", fontWeight = FontWeight.SemiBold)
            if (source != null) {
                val type = if (zip) "ZIP" else "Папка"
                Text(
                    name?.let { "$type · $it" } ?: "$type на устройстве",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "Загрузка с GitHub отключена. Нажмите «Подготовить модели заранее» " +
                        "или запустите сессию.",
                    fontSize = 12.sp,
                )
            } else {
                Text(
                    "Выберите папку с моделями или ZIP без распаковки. " +
                        "Без выбранного набора недостающие файлы загрузятся с GitHub.",
                    fontSize = 12.sp,
                )
            }
            Text(
                "Копируются только нужные файлы. Для этих настроек потребуется около $approxMb МБ.",
                fontSize = 12.sp,
            )
            if (error != null) {
                Text(error, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < 300.dp) {
                    Column {
                        OutlinedButton(onClick = onFolder, enabled = enabled) { Text("Выбрать папку") }
                        OutlinedButton(onClick = onZip, enabled = enabled) { Text("Выбрать ZIP") }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onFolder,
                            enabled = enabled,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        ) {
                            Text("Выбрать папку")
                        }
                        OutlinedButton(
                            onClick = onZip,
                            enabled = enabled,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        ) {
                            Text("Выбрать ZIP")
                        }
                    }
                }
            }
            if (source != null) {
                TextButton(onClick = onDisconnect, enabled = enabled) { Text("Отключить") }
                Text("Подготовленные файлы останутся в приложении.", fontSize = 12.sp)
            }
        }
    }
}
