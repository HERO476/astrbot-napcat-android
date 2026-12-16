package io.github.hero476.astrbot.core.runtime

import kotlinx.coroutines.flow.Flow

interface GuestProcess {
    val output: Flow<String>
    suspend fun awaitExit(): Int
    fun terminate()
    fun kill()
}

fun interface GuestLauncher {
    suspend fun launch(script: String): GuestProcess
}
