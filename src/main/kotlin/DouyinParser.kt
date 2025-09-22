package com.bcz

import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import net.mamoe.mirai.console.plugin.jvm.JvmPluginDescription
import net.mamoe.mirai.console.plugin.jvm.KotlinPlugin
import net.mamoe.mirai.event.GlobalEventChannel
import net.mamoe.mirai.event.events.GroupMessageEvent
import net.mamoe.mirai.contact.Group
import net.mamoe.mirai.utils.ExternalResource
import net.mamoe.mirai.utils.ExternalResource.Companion.toExternalResource
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.serialization.kotlinx.json.*
import java.io.File
import java.io.FileOutputStream
import java.util.regex.Pattern
import io.ktor.utils.io.*

// -------------------- 数据模型 --------------------
@Serializable
data class DouyinApiResponse(
    val code: Int? = null,
    val msg: String? = null,
    val data: DouyinData? = null
)

@Serializable
data class DouyinData(
    val author: String? = null,
    val title: String? = null,
    val cover: String? = null,
    val url: String? = null
)

// -------------------- 插件主体 --------------------
object DouyinParser : KotlinPlugin(
    JvmPluginDescription(
        id = "com.bcz.douyin",
        name = "DouyinParser",
        version = "1.3.0"
    )
) {
    private val jsonConfig = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    private val httpClient = HttpClient(CIO) {
        install(ContentNegotiation) {
            json(jsonConfig)
        }
    }

    private val shortLinkPattern = Pattern.compile("https://v\\.douyin\\.com/[\\w/]+")
    private val longLinkPattern = Pattern.compile("https://www\\.douyin\\.com/video/\\d+")

    override fun onEnable() {
        logger.info("✅ DouyinParser 插件已启用")

        GlobalEventChannel.subscribeAlways<GroupMessageEvent> {
            val msg = message.contentToString()
            val matcher1 = shortLinkPattern.matcher(msg)
            val matcher2 = longLinkPattern.matcher(msg)

            var link: String? = null
            if (matcher1.find()) link = matcher1.group()
            if (matcher2.find()) link = matcher2.group()

            if (link != null) {
                launch {
                    try {
                        val apiUrl = "https://api.pearktrue.cn/api/video/douyin/?url=$link"
                        val parsed = parseV2obApi(apiUrl)
                        if (parsed != null && parsed.first.isNotBlank()) {
                            val (videoUrl, coverUrl, title) = parsed
                            val videoFile = downloadFile(videoUrl, "dy_", ".mp4")
                            sendShortVideoMessage(subject as Group, videoFile, coverUrl, title ?: "抖音视频")
                        } else {
                            subject.sendMessage("解析失败：未能提取视频地址")
                        }
                    } catch (e: Exception) {
                        subject.sendMessage("解析失败：${e.message}")
                        logger.error("解析抖音视频失败", e)
                    }
                }
            }
        }
    }

    // -------------------- 解析 API，返回 Triple(videoUrl, coverUrl?, title?) --------------------
    private suspend fun parseV2obApi(apiUrl: String): Triple<String, String?, String?>? {
        val raw = try {
            httpClient.get(apiUrl).bodyAsText()
        } catch (e: Exception) {
            logger.warning("请求 v2ob API 失败: ${e.message}")
            return null
        }

        logger.info("v2ob 原始返回: $raw")

        // 1) 尝试直接反序列化成 DouyinApiResponse（正常情况）
        try {
            val obj = jsonConfig.decodeFromString(DouyinApiResponse.serializer(), raw)
            val video = obj.data?.url
            val cover = obj.data?.cover
            val title = obj.data?.title
            if (!video.isNullOrBlank()) {
                return Triple(video, cover, title)
            }
        } catch (e: Exception) {
            logger.info("直接反序列化失败: ${e.message}")
        }

        // 2) 尝试解析成 JsonElement 并递归查找 url / cover / title
        try {
            val elem = jsonConfig.parseToJsonElement(raw)
            val url = findFirstKeyString(elem, "url")
            val cover = findFirstKeyString(elem, "cover")
            val title = findFirstKeyString(elem, "title")
            if (!url.isNullOrBlank()) return Triple(url, cover, title)
        } catch (e: Exception) {
            logger.info("解析为 JsonElement 失败: ${e.message}")
        }

        // 3) 正则最后兜底，找出任意 http(s) 链接（选第一个合理的）
        val regex = Regex("""https?://[^\s"'<>\\)]+""")
        val m = regex.find(raw)
        if (m != null) {
            val candidate = m.value.trimEnd(',', ')', '"', '\'')
            // 简单过滤：确保看起来是视频/媒体/cdn 地址或包含常见 douyin 关键字
            if (candidate.contains(".mp4") || candidate.contains("douyinvod") || candidate.contains("douyin") || candidate.contains("tiktokcdn")) {
                return Triple(candidate, null, null)
            } else {
                // 仍然返回第一个链接作为最后手段
                return Triple(candidate, null, null)
            }
        }

        return null
    }

    // 递归查找 JsonElement 中第一个匹配的 key（返回字符串值或 null）
    private fun findFirstKeyString(elem: JsonElement, key: String): String? {
        when (elem) {
            is JsonObject -> {
                elem[key]?.let {
                    if (it is JsonPrimitive && it.isString) return it.content
                    if (it is JsonPrimitive) return it.content
                    // 如果 data 是字符串形式的 JSON（例如 "data": "{\"url\":\"...\"}"），再试一次
                    if (it is JsonPrimitive && it.content.startsWith("{")) {
                        try {
                            val inner = jsonConfig.parseToJsonElement(it.content)
                            val found = findFirstKeyString(inner, key)
                            if (!found.isNullOrBlank()) return found
                        } catch (_: Exception) { }
                    }
                }
                for ((_, v) in elem) {
                    val found = findFirstKeyString(v, key)
                    if (!found.isNullOrBlank()) return found
                }
            }
            is JsonArray -> {
                for (e in elem) {
                    val found = findFirstKeyString(e, key)
                    if (!found.isNullOrBlank()) return found
                }
            }
            else -> {}
        }
        return null
    }

    // -------------------- 下载文件（流式） --------------------
    private suspend fun downloadFile(url: String, prefix: String, suffix: String): File {
        val resp: HttpResponse = httpClient.get(url)
        val file = File(dataFolder, "${prefix}${System.currentTimeMillis()}$suffix")

        withContext(Dispatchers.IO) {
            FileOutputStream(file).use { fos ->
                val channel: ByteReadChannel = resp.bodyAsChannel()
                val buffer = ByteArray(8 * 1024)
                while (!channel.isClosedForRead) {
                    val read = channel.readAvailable(buffer, 0, buffer.size)
                    if (read == -1) break
                    fos.write(buffer, 0, read)
                }
                fos.flush()
                channel.cancel() // ✅ 记得手动关闭 ByteReadChannel
            }
        }
        return file
    }

    // -------------------- 发送短视频（你之前提供的实现） --------------------
    private suspend fun sendShortVideoMessage(group: Group, videoFile: File, thumbnailUrl: String?, title: String) {
        if (!videoFile.exists()) {
            logger.warning("视频文件不存在: ${videoFile.name}")
            return
        }

        var thumbnailFile: File? = null
        var videoResource: ExternalResource? = null
        var thumbnailResource: ExternalResource? = null

        try {
            val thumbnailJob = async(Dispatchers.IO) {
                if (thumbnailUrl != null) {
                    try {
                        downloadFile(thumbnailUrl, "thumb_", ".jpg")
                    } catch (e: Exception) {
                        logger.warning("封面下载失败: ${e.message}")
                        null
                    }
                } else null
            }

            val videoResourceJob = async(Dispatchers.IO) {
                try {
                    videoFile.toExternalResource("mp4")
                } catch (e: Exception) {
                    logger.error("视频资源准备失败: ${e.message}")
                    null
                }
            }

            thumbnailFile = thumbnailJob.await()
            val thumbnailToUse = thumbnailFile ?: generateDefaultThumbnail()
            thumbnailResource = thumbnailToUse.toExternalResource("jpg")

            videoResource = videoResourceJob.await()
            if (videoResource == null) {
                logger.error("视频资源准备失败")
                return
            }

            withTimeout(30000) {
                val shortVideo = group.uploadShortVideo(thumbnailResource, videoResource, videoFile.name)
                group.sendMessage("🎬 $title")
                group.sendMessage(shortVideo)
                logger.info("✅ 视频发送成功: ${videoFile.name}")
            }

        } catch (e: Exception) {
            logger.error("视频发送失败: ${e.message}")
        } finally {
            withContext(Dispatchers.IO) {
                try { videoResource?.close() } catch (_: Exception) {}
                try { thumbnailResource?.close() } catch (_: Exception) {}
                delay(2000)
                videoFile.delete()
                thumbnailFile?.delete()
            }
        }
    }

    private fun generateDefaultThumbnail(): File {
        return File(dataFolder, "default.jpg").apply {
            if (!exists()) {
                writeBytes(ByteArray(0))
            }
        }
    }
}