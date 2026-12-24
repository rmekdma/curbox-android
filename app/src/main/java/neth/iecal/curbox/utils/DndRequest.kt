package neth.iecal.curbox.utils

/**
 * Whether one feature wants Do Not Disturb on. Every change is passed to [onChange], which reads
 * [isOn] from each feature and applies the result.
 */
class DndRequest(private val onChange: () -> Unit) {
    @Volatile
    var isOn = false
        private set

    private var ended = false

    @Synchronized
    fun set(on: Boolean) {
        if (ended || isOn == on) return
        isOn = on
        onChange()
    }

    /**
     * Takes the request back for good when the feature stops. Cancelling a coroutine does not wait
     * for it, so one that is still finishing could otherwise ask again after this.
     */
    @Synchronized
    fun end() {
        set(false)
        ended = true
    }
}
