package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Test

class AppPickerFilterTest {
    private val apps = listOf(
        AppEntry("jp.naver.line.android", "LINE"),
        AppEntry("com.google.android.gm", "Gmail"),
        AppEntry("com.slack", "slack"),
        AppEntry("com.google.android.gm", "Gmail"),
        AppEntry("com.example.alpha", "Alpha"),
    )

    @Test
    fun selectedAppsComeFirstThenByName() {
        val result = AppPickerFilter.sortAndFilter(apps, setOf("com.slack"), "")
        assertEquals(listOf("com.slack", "com.example.alpha", "com.google.android.gm", "jp.naver.line.android"), result.map { it.packageName })
    }

    @Test
    fun filtersByLabelOrPackageIgnoringCase() {
        assertEquals(listOf("jp.naver.line.android"), AppPickerFilter.sortAndFilter(apps, emptySet(), "line").map { it.packageName })
        assertEquals(listOf("com.google.android.gm"), AppPickerFilter.sortAndFilter(apps, emptySet(), "GOOGLE").map { it.packageName })
        assertEquals(emptyList<AppEntry>(), AppPickerFilter.sortAndFilter(apps, emptySet(), "zzz"))
    }

    @Test
    fun selectedEntriesKeepsUninstalledPackages() {
        val result = AppPickerFilter.selectedEntries(apps, setOf("com.slack", "com.removed.app"))
        assertEquals(listOf("com.removed.app", "slack"), result.map { it.label })
    }
}
