package dev.felix.mavensearch.net

import com.intellij.util.io.HttpRequests
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection

/**
 * 走 [HttpRequests] 而不是 java.net.http.HttpClient：它会自动应用 IDE 的代理与证书设置，
 * 这对以后接公司内网 Nexus 是刚需。
 */
class IntellijHttpFetcher : HttpFetcher {

    override suspend fun get(url: String, accept: String, timeoutMs: Int): HttpResult =
        withContext(Dispatchers.IO) {
            try {
                HttpRequests.request(url)
                    .accept(accept)
                    .connectTimeout(timeoutMs)
                    .readTimeout(timeoutMs)
                    .productNameAsUserAgent()
                    .throwStatusCodeException(false)
                    .connect { request ->
                        val code = (request.connection as HttpURLConnection).responseCode
                        HttpResult(code, if (code in 200..299) request.readString() else "")
                    }
            } catch (e: IOException) {
                throw HttpException(e.message ?: "network error", cause = e)
            }
        }

    override suspend fun getSuffix(url: String, suffixBytes: Int, timeoutMs: Int): BinaryRange =
        requestRange(url, "bytes=-$suffixBytes", timeoutMs)

    override suspend fun getRange(url: String, start: Long, end: Long, timeoutMs: Int): BinaryRange =
        requestRange(url, "bytes=$start-$end", timeoutMs)

    private suspend fun requestRange(url: String, range: String, timeoutMs: Int): BinaryRange =
        withContext(Dispatchers.IO) {
            try {
                HttpRequests.request(url)
                    .accept("application/java-archive")
                    .connectTimeout(timeoutMs)
                    .readTimeout(timeoutMs)
                    .productNameAsUserAgent()
                    .throwStatusCodeException(false)
                    .tuner { connection ->
                        connection.setRequestProperty("Range", range)
                    }
                    .connect { request ->
                        val connection = request.connection as HttpURLConnection
                        val code = connection.responseCode
                        // 服务器忽略 Range 时会返回整个文件。大 jar 有几十 MB，
                        // 4 路并发全量读会把内存和带宽打满，因此按上限截断：
                        // 截断后的载荷不够定位中央目录，会走“无法确认”而不是误判。
                        val bytes = if (code in 200..299) {
                            request.inputStream.use { it.readAtMost(MAX_RESPONSE_BYTES) }
                        } else {
                            ByteArray(0)
                        }
                        toBinaryRange(code, bytes, connection.getHeaderField("Content-Range"))
                    }
            } catch (e: IOException) {
                throw HttpException(e.message ?: "network error", cause = e)
            }
        }

    private fun toBinaryRange(code: Int, bytes: ByteArray, contentRange: String?): BinaryRange {
        if (code == HttpURLConnection.HTTP_PARTIAL) {
            val parsed = parseContentRange(contentRange)
            if (parsed != null) {
                return BinaryRange(bytes, parsed.first, parsed.second, code)
            }
            // 206 但拿不到 Content-Range：无法确认绝对偏移，按保守方式处理
            return BinaryRange(bytes, 0, bytes.size.toLong(), code)
        }
        // 200 表示服务器忽略了 Range，返回的是完整资源
        return BinaryRange(bytes, 0, bytes.size.toLong(), code)
    }

    internal companion object {
        /** 单次二进制响应的读取上限（16 MiB）：远超尾窗与中央目录所需，又能挡住整 jar 读入。 */
        const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024

        /** 最多读 [limit] 字节；流提前结束则返回实际读到的内容。 */
        fun java.io.InputStream.readAtMost(limit: Int): ByteArray {
            val buffer = java.io.ByteArrayOutputStream(minOf(limit, 64 * 1024))
            val chunk = ByteArray(8 * 1024)
            var remaining = limit
            while (remaining > 0) {
                val read = read(chunk, 0, minOf(chunk.size, remaining))
                if (read < 0) break
                buffer.write(chunk, 0, read)
                remaining -= read
            }
            return buffer.toByteArray()
        }

        /**
         * 解析 `bytes 100-199/1234`，返回 (起始偏移, 总大小)。
         *
         * 放在 companion 里是为了可独立测试：这是 Range 校验正确性的关键，
         * 解析错会让整个 jar 探测按错误偏移切片。
         */
        fun parseContentRange(value: String?): Pair<Long, Long>? {
            if (value == null) return null
            val match = CONTENT_RANGE.find(value) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val total = match.groupValues[3].toLongOrNull() ?: return null
            return start to total
        }

        private val CONTENT_RANGE = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""")
    }
}