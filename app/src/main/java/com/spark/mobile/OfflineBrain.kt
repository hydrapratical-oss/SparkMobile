package com.spark.mobile

import com.llamatik.library.platform.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

object OfflineBrain {
    private val lock = Mutex()
    @Volatile
    var loadedModelName: String? = null
        private set

    suspend fun loadModel(file: File): Result<String> = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                require(file.isFile && file.length() > 1_000_000L) {
                    "Invalid GGUF model file: ${file.name}"
                }
                val loaded = LlamaBridge.initGenerateModel(file.absolutePath)
                check(loaded) {
                    "Model failed to load into memory. Close other apps and try qwen2.5-1.5b.gguf."
                }
                loadedModelName = file.name
                file.name
            }
        }
    }

    suspend fun chat(system: String, user: String): String = withContext(Dispatchers.IO) {
        lock.withLock {
            check(loadedModelName != null) { "No offline GGUF model loaded." }
            val reply = LlamaBridge.generateWithContext(
                systemPrompt = system.trim(),
                contextBlock = "",
                userPrompt = user.trim()
            )
            reply.substringBefore("<|im_end|>").trim()
        }
    }
}
