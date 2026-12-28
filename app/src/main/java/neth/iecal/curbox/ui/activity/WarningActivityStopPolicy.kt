package neth.iecal.curbox.ui.activity

internal object WarningActivityStopPolicy {
    fun shouldFinish(
        isChangingConfigurations: Boolean,
        isAwaitingScanResult: Boolean
    ): Boolean = !isChangingConfigurations && !isAwaitingScanResult
}
