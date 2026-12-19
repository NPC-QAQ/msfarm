package com.msfarmer.library.accessibility

import com.msfarmer.library.model.NormalizedPoint

interface GestureDispatcher {
    fun isReady(): Boolean
    suspend fun tap(point: NormalizedPoint, durationMs: Long = 110L): Boolean
    suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long = 450L): Boolean
    suspend fun slingshotDrag(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long = 450L): Boolean
}
