package neth.iecal.curbox.utils

import java.io.File
import java.io.RandomAccessFile

/**
 * 크기 상한이 있는 append 전용 로그 파일.
 * 상한을 넘으면 가장 오래된 바이트부터 버리고 최신 내용을 [maxBytes] 이하로 남긴다.
 */
class CrashLogFile(private val file: File, private val maxBytes: Long = DEFAULT_MAX_BYTES) {

    @Synchronized
    fun append(text: String) {
        file.appendText(text)
        if (file.length() > maxBytes) trimToCap()
    }

    // 잘라낸 뒤 바로 다시 상한에 닿지 않도록 절반까지 줄인다. 상한이 작으면 상한 그대로 쓴다.
    private fun trimToCap() {
        val keep = maxBytes / 2
        val bytes = RandomAccessFile(file, "r").use { raf ->
            raf.seek(raf.length() - keep)
            ByteArray(keep.toInt()).also { raf.readFully(it) }
        }
        file.writeBytes(bytes)
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 512L * 1024
    }
}
