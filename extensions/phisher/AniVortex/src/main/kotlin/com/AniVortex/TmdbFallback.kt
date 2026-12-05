/*
 * Reconstructed Kotlin module derived from AniVortex.cs3 (v17, GPLv3-or-later).
 * Original author attribution: Phisher98.
 */
package com.phisher98.net

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

class TmdbFallback : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != PRIMARY_HOST) {
            return chain.proceed(request)
        }

        val fallback = request.newBuilder()
            .url(request.url.newBuilder().host(FALLBACK_HOST).build())
            .build()

        if (System.currentTimeMillis() < primaryDownUntil) {
            return try {
                chain.proceed(fallback)
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                primaryDownUntil = 0L
                chain.proceed(request)
            }
        }

        return try {
            chain.withConnectTimeout(PRIMARY_CONNECT_SECONDS, TimeUnit.SECONDS).proceed(request)
        } catch (e: IOException) {
            if (chain.call().isCanceled()) throw e
            Log.w("TmdbFallback", "api.themoviedb.org failed (${e.message}), using api.tmdb.org")
            val response = chain.proceed(fallback)
            primaryDownUntil = System.currentTimeMillis() + RETRY_PRIMARY_AFTER_MS
            response
        }
    }

    companion object {
        private const val PRIMARY_HOST = "api.themoviedb.org"
        private const val FALLBACK_HOST = "api.tmdb.org"
        private const val PRIMARY_CONNECT_SECONDS = 5
        private const val RETRY_PRIMARY_AFTER_MS = 600_000L

        @Volatile
        private var primaryDownUntil: Long = 0L

        fun install() {
            runCatching {
                synchronized(System.getProperties()) {
                    val client = app.baseClient
                    if (client.interceptors.none { it is TmdbFallback }) {
                        app.baseClient = client.newBuilder()
                            .addInterceptor(TmdbFallback())
                            .build()
                    }
                }
            }
        }
    }
}
