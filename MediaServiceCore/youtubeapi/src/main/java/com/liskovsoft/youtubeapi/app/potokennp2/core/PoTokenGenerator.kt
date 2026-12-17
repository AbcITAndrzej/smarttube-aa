package com.liskovsoft.youtubeapi.app.potokennp2.core

import android.content.Context
import java.io.Closeable

internal interface PoTokenGenerator : Closeable {
    fun generatePoToken(identifier: String): String

    val expirationMs: Long

    fun isExpired(): Boolean = System.currentTimeMillis() > expirationMs

    interface Factory {
        fun newPoTokenGenerator(context: Context): PoTokenGenerator
    }
}
