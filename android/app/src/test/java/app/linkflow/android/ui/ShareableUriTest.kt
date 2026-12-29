package app.linkflow.android.ui

import android.net.Uri
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareableUriTest {
    private val context = RuntimeEnvironment.getApplication()
    private val own = "${context.packageName}.fileprovider"

    private fun ok(uri: String) = isShareableUri(context, Uri.parse(uri))

    @Test
    fun ほかのアプリのcontentだけを受け付ける() {
        assertTrue(ok("content://media/external/images/media/1"))
        assertTrue(ok("content://com.example.fileprovider/a.pdf"))
        // もう一方の版の LinkFlow も、別のアプリとして扱う
        assertTrue(ok("content://${context.packageName}.other.fileprovider/a"))
        assertTrue(ok("content://10@media/external/images/media/1"))
    }

    @Test
    fun 自分のファイルやfileは受け付けない() {
        assertFalse(ok("file:///data/data/${context.packageName}/files/a"))
        assertFalse(ok("FILE:///sdcard/a.png"))
        assertFalse(ok("content://$own/received/a"))
        assertFalse(ok("content://0@$own/received/a"))
        assertFalse(ok("content:///a"))
        assertFalse(ok("/data/data/${context.packageName}/files/a"))
    }
}
