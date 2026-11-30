package neth.iecal.curbox.utils

import android.util.Log
import neth.iecal.curbox.BuildConfig

/**
 * info, debug, verbose 로그의 유일한 진입점이다. release 빌드에서는 아무것도 출력하지 않는다.
 * release는 minify를 쓰지 않아 R8로 제거할 수 없으므로 여기서 막는다.
 * warning과 error는 [Log.w], [Log.e]를 그대로 쓴다.
 * 직접 호출은 NoDirectInfoLogTest가 막는다.
 */
object AppLog {
    fun i(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.i(tag, message)
    }

    fun d(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.d(tag, message)
    }

    fun v(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.v(tag, message)
    }
}
