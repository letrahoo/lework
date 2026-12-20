package dev.lework.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

internal actual fun observeApnsEndpoint(): Flow<AttentionEndpoint?> = flowOf(null)
