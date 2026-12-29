package com.fastgithub.android.dns

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * DNS-over-HTTPS 客户端（RFC 8484，POST + application/dns-message）。
 *
 * 多源并发：不同递归解析器会给出不同的 CDN 边缘，合并后交给探测环节择优。
 * 只用国内可达的 DoH 端点；Cloudflare/Google 在境内通常不可达，不加。
 */
class DohClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    private val media = "application/dns-message".toMediaType()

    private val endpoints = listOf(
        "https://dns.alidns.com/dns-query",
        "https://doh.pub/dns-query",
        "https://doh.360.cn/dns-query",
    )

    suspend fun query(name: String, qtype: Int = DnsCodec.TYPE_A): List<String> =
        withContext(Dispatchers.IO) {
            val body = DnsCodec.buildDohQuery(name, qtype)
            endpoints.shuffled().map { ep ->
                async {
                    runCatching {
                        val req = Request.Builder()
                            .url(ep)
                            .header("accept", "application/dns-message")
                            .post(body.toRequestBody(media))
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) emptyList()
                            else {
                                val bytes = resp.body?.bytes()
                                if (bytes == null) emptyList() else DnsCodec.parseAAnswers(bytes)
                            }
                        }
                    }.getOrElse { emptyList() }
                }
            }.awaitAll().flatten().distinct()
        }
}
