package io.github.russianranger.wurmlauncher

/** Foreground work that owns the server workspace. Only RUN opens the world for writing. */
enum class ServerTask {
    RUN,
    /** Record every file's hash for a later comparison. */
    BASELINE,
    /** Compare with the recorded hashes. */
    CHECK,
    /** Check an interrupted world and, only if everything passes, allow it to start again. */
    KEEP_WORLD
}
