package app.linkflow.android.data

/** アプリ選択の一覧に出す 1 行（パッケージ名と表示名） */
data class AppEntry(val packageName: String, val label: String)

/**
 * 通知を PC へ送るアプリを選ぶ一覧の並べ替えと絞り込み（純粋関数。テストする）。
 */
object AppPickerFilter {
    /**
     * 同じパッケージは 1 つにまとめ、検索語（表示名かパッケージ名に含まれるか、大文字小文字は区別しない）で絞り込み、
     * 選んだアプリを先に、その中は表示名の順に並べる。
     */
    fun sortAndFilter(apps: List<AppEntry>, selected: Set<String>, query: String): List<AppEntry> {
        val q = query.trim()
        return apps
            .distinctBy { it.packageName }
            .filter { q.isEmpty() || it.label.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true) }
            .sortedWith(
                compareBy<AppEntry> { it.packageName !in selected }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
                    .thenBy { it.packageName },
            )
    }

    /**
     * 選んだアプリの表示用の一覧。端末から消えたアプリ（一覧に無いパッケージ）もパッケージ名で残す。
     */
    fun selectedEntries(apps: List<AppEntry>, selected: Set<String>): List<AppEntry> {
        val byPackage = apps.associateBy { it.packageName }
        return selected
            .map { pkg -> byPackage[pkg] ?: AppEntry(pkg, pkg) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }
}
