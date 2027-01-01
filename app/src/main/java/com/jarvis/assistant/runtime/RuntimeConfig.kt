package com.jarvis.assistant.runtime

import java.security.SecureRandom

/** Fixed settings for the on-device model server. Pure, so the command line can be unit-tested. */
object RuntimeConfig {
    const val MODEL_FILE = "qwen2.5-1.5b-instruct-q4_k_m.gguf"
    const val MODEL_NAME = "qwen2.5-1.5b-instruct"
    const val BINARY = "libllama_server.so"
    const val BUILTIN_PROFILE_ID = "builtin-on-device-qwen"
    const val DEFAULT_MODEL_ID = "1.5b"

    /** Tried in order. Both are public Hugging Face repositories for the same model (Qwen2.5-1.5B-Instruct, Q4_K_M). */
    val MODEL_URLS = listOf(
        "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
        "https://huggingface.co/bartowski/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/Qwen2.5-1.5B-Instruct-Q4_K_M.gguf",
    )

    /**
     * Offline LLM sizes the user can pick (Phase 3). All are free Qwen2.5-Instruct Q4_K_M GGUF files.
     * Byte sizes were checked from the Hugging Face HTTP headers on 2027-01-01; installed size is the GGUF size only.
     */
    data class ModelOption(
        val id: String,
        val label: String,
        val sizeLabel: String,
        val fileName: String,
        val modelName: String,
        val urls: List<String>,
        val approxBytes: Long,
    )

    val MODELS = listOf(
        ModelOption("1.5b", "Qwen2.5 1.5B", "~1.1 GB", MODEL_FILE, MODEL_NAME, MODEL_URLS, 1_117_320_736L),
        ModelOption(
            "3b", "Qwen2.5 3B", "~2.1 GB", "qwen2.5-3b-instruct-q4_k_m.gguf", "qwen2.5-3b-instruct",
            listOf("https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf"),
            2_104_932_768L,
        ),
        ModelOption(
            "7b", "Qwen2.5 7B", "~4.7 GB", "qwen2.5-7b-instruct-q4_k_m.gguf", "qwen2.5-7b-instruct",
            listOf("https://huggingface.co/bartowski/Qwen2.5-7B-Instruct-GGUF/resolve/main/Qwen2.5-7B-Instruct-Q4_K_M.gguf"),
            4_683_074_240L,
        ),
    )

    fun byId(id: String?): ModelOption = MODELS.firstOrNull { it.id == id } ?: MODELS.first()

    /** Four threads on an 8-core phone: the big cores do the work, the small ones keep the rest of the phone responsive. */
    fun threadsFor(cores: Int): Int = (cores / 2).coerceIn(2, 4)

    /**
     * The listener is a filesystem socket inside the application's private directory.
     */
    fun args(model: String, socketPath: String, apiKey: String, threads: Int, context: Int = 4096): List<String> = listOf(
        "-m", model,
        "--host", socketPath,
        "-c", context.toString(),
        "-t", threads.toString(),
        "-np", "1",
        "--cache-ram", "512",
        "--api-key", apiKey,
        "--no-webui",
    )

    fun newApiKey(): String {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

/** What the runtime supervisor should do after a periodic check. */
object RuntimePolicy {
    enum class Action { NONE, RESTART, KILL_HUNG, STOP_IDLE }

    fun next(processAlive: Boolean, failedHealthChecks: Int, idleMs: Long, keepWarmMs: Long): Action = when {
        !processAlive -> if (keepWarmMs > 0 && idleMs > keepWarmMs) Action.STOP_IDLE else Action.RESTART
        failedHealthChecks >= 3 -> Action.KILL_HUNG
        keepWarmMs > 0 && idleMs > keepWarmMs -> Action.STOP_IDLE
        else -> Action.NONE
    }

    /** 2 s, 4 s, 8 s ... at most a minute. */
    fun restartDelayMs(consecutiveCrashes: Int): Long = (2000L shl (consecutiveCrashes - 1).coerceIn(0, 5)).coerceAtMost(60_000L)

    /** After this many crashes in a row the runtime stays down and says why, instead of restarting forever. */
    fun giveUp(consecutiveCrashes: Int) = consecutiveCrashes >= 5
}
