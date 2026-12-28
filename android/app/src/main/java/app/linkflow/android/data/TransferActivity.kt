package app.linkflow.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** ファイルを送受信している数。更新を始めてよいか・知らせてよいかの判断に使う */
object TransferActivity {
    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count.asStateFlow()

    val isBusy: Boolean get() = _count.value > 0

    /** [block] が終わる（失敗・取り消しも含む）まで「送受信中」として数える */
    inline fun <T> track(block: () -> T): T {
        begin()
        try {
            return block()
        } finally {
            end()
        }
    }

    @PublishedApi
    internal fun begin() = _count.update { it + 1 }

    @PublishedApi
    internal fun end() = _count.update { it - 1 }
}
