package com.opencode.sereno.data

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

/**
 * Leitura e gravação de arquivos JSON com proteção contra arquivo truncado.
 *
 * A gravação acontece em uma thread própria, em ordem, para não travar a interface.
 * Antes de substituir o arquivo, o conteúdo anterior é copiado para `.bak`.
 */
internal object JsonFile {
    private const val TAG = "SerenoStorage"

    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "sereno-json-writer").apply { isDaemon = true }
    }

    fun readText(file: File): String? {
        for (candidate in listOf(file, backupOf(file))) {
            if (!candidate.exists()) continue
            val text = runCatching { candidate.readText() }
                .onFailure { Log.w(TAG, "Não foi possível ler ${candidate.name}", it) }
                .getOrNull()
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    fun writeAsync(file: File, text: String) {
        writer.execute { write(file, text) }
    }

    fun write(file: File, text: String): Boolean = runCatching {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray())
            out.flush()
            out.fd.sync()
        }
        if (file.exists() && file.length() > 0L) {
            runCatching { file.copyTo(backupOf(file), overwrite = true) }
                .onFailure { Log.w(TAG, "Não foi possível atualizar o backup de ${file.name}", it) }
        }
        move(tmp, file)
        true
    }.onFailure { Log.e(TAG, "Falha ao gravar ${file.name}", it) }.getOrDefault(false)

    private fun move(from: File, to: File) {
        runCatching {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        }.onFailure { first ->
            runCatching {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.onFailure {
                if (!from.renameTo(to)) throw first
            }
        }
    }

    private fun backupOf(file: File) = File(file.parentFile, "${file.name}.bak")
}
