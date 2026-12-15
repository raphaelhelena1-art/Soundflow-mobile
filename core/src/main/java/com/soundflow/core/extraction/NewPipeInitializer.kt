package com.soundflow.core.extraction

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private class InMemoryCookieJar : CookieJar {
    private val cookieStore = ConcurrentHashMap<String, List<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        cookieStore[url.host] = cookies
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val matchingCookies = mutableListOf<Cookie>()
        for ((host, cookies) in cookieStore) {
            if (url.host.endsWith(host) || host.endsWith(url.host)) {
                matchingCookies.addAll(cookies)
            }
        }
        return matchingCookies
    }
}

object NewPipeInitializer {
    @Volatile private var initialized = false
    val sharedCookieJar: CookieJar = InMemoryCookieJar()
    val sharedOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(sharedCookieJar)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun init() {
        if (initialized) return
        NewPipe.init(SoundFlowDownloader(sharedOkHttpClient), Localization("fr", "FR"), ContentCountry("FR"))
        initialized = true
    }
}
