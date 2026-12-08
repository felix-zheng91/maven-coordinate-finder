package dev.felix.mavensearch.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.CollectionListModel
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import dev.felix.mavensearch.i18n.MavenSearchBundle
import dev.felix.mavensearch.model.ArtifactCoordinates
import dev.felix.mavensearch.model.ArtifactSearchResult
import dev.felix.mavensearch.model.ArtifactVersion
import dev.felix.mavensearch.model.ClassMatch
import dev.felix.mavensearch.model.DependencyFormat
import dev.felix.mavensearch.search.QueryClassifier
import dev.felix.mavensearch.search.QueryIntent
import dev.felix.mavensearch.search.SearchMode
import dev.felix.mavensearch.service.MavenSearchService
import dev.felix.mavensearch.source.SourceCapability
import dev.felix.mavensearch.settings.MavenSearchSettings
import dev.felix.mavensearch.snippet.DependencySnippetBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.Locale
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

class MavenSearchPanel(private val project: Project) : Disposable {

    private val service = MavenSearchService.getInstance()
    private val settings: MavenSearchSettings.State
        get() = MavenSearchSettings.getInstance().state

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)

    private val queryField = JBTextField()
    private val searchButton = JButton()
    private val sourceCombo = ComboBox<SourceItem>()
    private val modeCombo = ComboBox<SearchMode>()
    private val intentLabel = JBLabel()

    private val artifactModel = CollectionListModel<ArtifactRow>()
    private val artifactList = JBList(artifactModel)
    private val versionModel = CollectionListModel<ArtifactVersion>()
    private val versionList = JBList(versionModel)
    private val versionHeader = JBLabel()

    private val statusLabel = JBLabel()
    private val versionFilterField = JBTextField()
    private val releasesOnlyCheck = JCheckBox()
    private val sortVersionsCheck = JCheckBox()
    private val formatCombo = ComboBox<DependencyFormat>()
    private val showRelocatedCheck = JCheckBox()
    private val copyButton = JButton()
    private val loadMoreButton = JButton()
    private val refreshButton = JButton()

    private val splitter = OnePixelSplitter(true, "MavenSearch.splitter", 0.55f)

    private var searchJob: Job? = null
    private var versionJob: Job? = null
    private var verificationJob: Job? = null

    /**
     * 世代号是防串台的最后一道保险：Job.cancel() 打断不了已经发出的阻塞式 socket 读，
     * 只有回到 EDT 后比对世代号，才能保证旧请求不会覆盖新结果。
     */
    private var searchGeneration = 0L
    private var versionGeneration = 0L

    private var lastRows: List<ArtifactRow> = emptyList()

    /**
     * 上一次真正发起搜索的查询串与时刻。
     *
     * 搜索现在由用户显式触发，唯一还会连续触发它的是按住的回车（键盘重复）。
     * 记下这两个值就能在同一查询的连击里挡住重复请求。
     */
    private var lastTriggeredQuery: String? = null
    private var lastTriggeredAt: Long = 0L

    /** 关键词搜索已取回的条数与索引报告的总数，用于“加载更多”。 */
    private var keywordQuery: String? = null
    private var keywordTotal: Int? = null
    private var allVersions: List<ArtifactVersion> = emptyList()
    private var persistentStatus: String = ""
    private var initializing = true

    private var resultsPhase: ResultsPhase = ResultsPhase.IDLE
    /** 当前阶段对应的查询串，用于把"正在搜索什么"写进结果框。 */
    private var resultsPhaseQuery: String = ""
    /** 失败阶段要展示的错误摘要（如 HTTP 状态码）。 */
    private var resultsPhaseDetail: String = ""
    /** 本轮搜索的开始时刻（System.nanoTime），结果框据此显示已用秒数。 */
    private var resultsPhaseStartedAt: Long = 0L

    private val statusResetTimer = Timer(2000) { restoreStatus() }.apply { isRepeats = false }

    /**
     * 结果框进度心跳。
     *
     * 一次请求可能持续数秒（类名降级路径还要逐个校验 jar）。只写一次静态的"搜索中…"
     * 与卡死无法区分，所以按固定节拍重绘已用时间，让用户看到它确实在走。
     */
    private val resultsProgressTimer = Timer(250) { updateResultsPlaceholder() }.apply {
        isRepeats = true
    }

    val component: JComponent

    init {
        configureWidgets()
        component = buildComponent()
        loadSources()
        installListeners()
        installKeyBindings()
        initializing = false
        updateIntentHint()
    }

    /** 供工具窗在窗口可见后聚焦，避免构造期 requestFocus 拿不到焦点。 */
    val preferredFocusableComponent: JComponent
        get() = queryField

    // ---------------------------------------------------------------- 搜索

    /**
     * 显式触发一次搜索。
     *
     * 只有搜索按钮、回车、刷新这三个用户动作会走到这里。打字不再自动搜索：
     * 自动搜索会在每输入一个字符后就发请求，结果框在没有明确意图的情况下被反复改写，
     * 用户既没法把一句话打完，也分不清框里的结果对应的是哪一次输入。
     *
     * [force] 用于"刷新"这类明确要求重来的动作，跳过重复判定。
     */
    private fun startSearch(force: Boolean = false) {
        val text = queryField.text.trim()

        // 防抖从"输入停顿"改成"两次搜索的最小间隔"：现在搜索由用户显式触发，
        // 唯一还会连续触发它的就是按住回车（键盘自动重复）。同一查询在窗口内重复触发不重发，
        // 否则每次按键都会取消上一个请求，既浪费一轮往返，也让结果框来回闪。
        val now = System.nanoTime()
        val sameQuery = text == lastTriggeredQuery
        if (!force && sameQuery) {
            val inFlight = searchJob?.isActive == true
            val sinceMs = (now - lastTriggeredAt) / 1_000_000
            if (inFlight || sinceMs < settings.debounceMs.coerceAtLeast(0)) return
        }

        // 先取消在途请求，再判断输入是否为空：清空输入同样意味着上一轮结果作废
        val generation = ++searchGeneration
        searchJob?.cancel()
        verificationJob?.cancel()

        if (text.isEmpty()) {
            clearResults()
            updateIntentHint(null)
            return
        }

        lastTriggeredQuery = text
        lastTriggeredAt = now

        val mode = modeCombo.selectedItem as? SearchMode ?: SearchMode.AUTO
        val intent = resolveIntent(text, mode)
        updateIntentHint(intent)

        if (mode == SearchMode.CLASS && !text.contains('.')) {
            clearResults()
            // 这次输入被前置校验挡下，根本没有发起请求；结果框必须说明原因，
            // 否则它停在"输入关键词开始搜索"，用户会以为搜索静默失败了。
            val hint = MavenSearchBundle.message("status.class.needs.fqcn")
            persistentStatus = hint
            restoreStatus()
            resultsPhase = ResultsPhase.NOTICE
            resultsPhaseDetail = hint
            updateResultsPlaceholder()
            return
        }

        searchJob = uiScope.launch {
            // 一次请求可能持续数秒（含降级路径的 jar 校验），结果框必须在等待期间就变成"搜索中"，
            // 否则整个往返过程中框里一直是上一次的内容，用户看不出这次搜索有没有真的发出去。
            showSearching(text)
            try {
                val startedAt = System.nanoTime()
                val outcome = runQuery(text, intent)
                if (generation != searchGeneration) return@launch
                applyOutcome(outcome, (System.nanoTime() - startedAt) / 1_000_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != searchGeneration) return@launch
                showError(e)
            } finally {
                // 世代号不匹配的早退分支也必须复位，否则复制按钮会一直停留在 disabled；
                // 但已被新搜索取代的旧请求不能复位后者的忙碌状态。
                if (generation == searchGeneration) finishSearching()
            }
        }
    }

    private fun resolveIntent(text: String, mode: SearchMode): QueryIntent = when (mode) {
        SearchMode.KEYWORD -> QueryIntent.Keyword(text)
        SearchMode.CLASS -> QueryIntent.ClassName(text)
        SearchMode.COORDINATES ->
            QueryClassifier.coordinatesOrNull(text)?.let { QueryIntent.Coordinates(it) }
                ?: QueryIntent.Keyword(text)
        SearchMode.AUTO -> QueryClassifier.classify(text)
    }

    private suspend fun runQuery(text: String, intent: QueryIntent): QueryOutcome = when (intent) {
        is QueryIntent.Coordinates -> {
            // 明确按坐标搜索：拼成 g:a 字段查询，交给数据源，不再当普通关键词
            val results = service.searchArtifacts(intent.value.id, settings.pageSize)
            QueryOutcome(
                rows = results.docs.map { it.toKeywordRow() },
                exactCount = results.docs.size,
                relocatedCount = 0,
                kind = OutcomeKind.KEYWORD,
                totalFound = results.totalFound,
                query = intent.value.id,
            )
        }

        is QueryIntent.ClassName -> {
            val outcome = service.searchByClassName(intent.fqcn, settings.pageSize)
            val exact = outcome.matches.filter { it.confidence == ClassMatch.Confidence.EXACT }
            val relocated = outcome.matches.filter { it.confidence == ClassMatch.Confidence.RELOCATED }
            QueryOutcome(
                rows = exact.map { it.toRow() } + relocated.map { it.toRow() },
                exactCount = exact.size,
                relocatedCount = relocated.size,
                kind = OutcomeKind.CLASS,
                degraded = outcome.degraded,
                fqcn = intent.fqcn,
            )
        }

        else -> {
            val page = service.searchArtifacts(text, settings.pageSize)
            QueryOutcome(
                rows = page.docs.map { it.toKeywordRow() },
                exactCount = page.docs.size,
                relocatedCount = 0,
                kind = OutcomeKind.KEYWORD,
                totalFound = page.totalFound,
                query = text,
            )
        }
    }

    /**
     * 关键词结果转行。
     *
     * 不展示搜索索引里的 latestVersion：它可能滞后数月（实测 guava 差 2 个版本），
     * 真正的版本信息以选中后加载的 maven-metadata.xml 为准。
     */
    private fun ArtifactSearchResult.toKeywordRow(): ArtifactRow {
        val count = versionCount ?: 0
        return ArtifactRow(
            coordinates = coordinates,
            hint = if (count > 0) {
                MavenSearchBundle.message("artifact.versionCount", count)
            } else {
                null
            },
            packaging = packaging,
        )
    }

    private fun ClassMatch.toRow(): ArtifactRow = ArtifactRow(
        coordinates = coordinates,
        matchedClassName = matchedClassNames.firstOrNull(),
        relocated = confidence == ClassMatch.Confidence.RELOCATED,
        verifyVersion = matchedVersion,
        packaging = packaging,
    )

    private fun applyOutcome(outcome: QueryOutcome, elapsedMs: Long) {
        lastRows = outcome.rows
        // 只有关键词结果支持继续翻页；类名结果由索引一次给定
        keywordQuery = if (outcome.kind == OutcomeKind.KEYWORD) outcome.query else null
        keywordTotal = if (outcome.kind == OutcomeKind.KEYWORD) outcome.totalFound else null
        updateLoadMoreButton()

        showRelocatedCheck.isVisible =
            outcome.kind == OutcomeKind.CLASS && outcome.relocatedCount > 0

        renderRows()
        persistentStatus = buildStatus(outcome, elapsedMs)
        restoreStatus()

        // 结果框的空态要分清三种"空"：真的有命中被全部过滤掉、索引没命中、还是失败了。
        // 之前它只会回到"输入关键词开始搜索"，看起来像用户没搜过。
        resultsPhase = when {
            artifactModel.size > 0 -> ResultsPhase.RESULTS
            outcome.rows.isNotEmpty() -> ResultsPhase.FILTERED
            else -> ResultsPhase.NO_RESULTS
        }
        updateResultsPlaceholder()

        // 降级路径本身已经逐条校验过 jar，不需要再验一遍
        if (outcome.kind == OutcomeKind.CLASS && !outcome.degraded) {
            outcome.fqcn?.let { launchVerification(it, outcome.rows) }
        }
    }

    /**
     * 结果先展示，再在后台用 repo1 的 jar 中央目录逐个确认。
     * 这是独立于搜索索引的第二来源：索引陈旧或返回错误时也能被兜住。
     */
    private fun launchVerification(fqcn: String, rows: List<ArtifactRow>) {
        val generation = searchGeneration
        // 独立 Job：新一轮搜索开始时取消上一轮，避免旧查询的 jar 探测继续占用连接。
        verificationJob?.cancel()
        verificationJob = uiScope.launch {
            val verifiable = rows.filter { !it.relocated && it.matchedClassName != null }
            // 超出上限的行必须显式标成“未校验”，否则用户会把「没有 ✓」读成「不存在」
            verifiable.drop(MAX_AUTO_VERIFY).forEach { markVerificationSkipped(it.coordinates) }
            verifiable
                .take(MAX_AUTO_VERIFY)
                .forEach { row ->
                    launch {
                        val verified = try {
                            service.verifyClass(
                                row.coordinates,
                                row.verifyVersion,
                                fqcn,
                                row.packaging,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 校验没跑成 ≠ 该类不存在：单独标记，让用户能区分
                            if (generation == searchGeneration) {
                                markVerificationFailed(row.coordinates)
                            }
                            return@launch
                        }
                        if (generation != searchGeneration) return@launch
                        markVerified(row.coordinates, verified)
                    }
                }
        }
    }

    private fun markVerified(coordinates: ArtifactCoordinates, verified: Boolean) {
        val index = lastRows.indexOfFirst { it.coordinates == coordinates }
        if (index < 0) return

        val updated = lastRows[index].copy(verified = verified)
        lastRows = lastRows.toMutableList().also { it[index] = updated }

        // 只替换模型元素，不重建模型：避免触发选中事件导致版本列表重复加载
        val visibleIndex = (0 until artifactModel.size).firstOrNull {
            artifactModel.getElementAt(it).coordinates == coordinates
        } ?: return
        artifactModel.setElementAt(updated, visibleIndex)
    }

    private fun markVerificationSkipped(coordinates: ArtifactCoordinates) {
        val index = lastRows.indexOfFirst { it.coordinates == coordinates }
        if (index < 0) return

        val updated = lastRows[index].copy(verifySkipped = true)
        lastRows = lastRows.toMutableList().also { it[index] = updated }

        val visibleIndex = (0 until artifactModel.size).firstOrNull {
            artifactModel.getElementAt(it).coordinates == coordinates
        } ?: return
        artifactModel.setElementAt(updated, visibleIndex)
    }

    private fun markVerificationFailed(coordinates: ArtifactCoordinates) {
        val index = lastRows.indexOfFirst { it.coordinates == coordinates }
        if (index < 0) return

        val updated = lastRows[index].copy(verifyFailed = true)
        lastRows = lastRows.toMutableList().also { it[index] = updated }

        val visibleIndex = (0 until artifactModel.size).firstOrNull {
            artifactModel.getElementAt(it).coordinates == coordinates
        } ?: return
        artifactModel.setElementAt(updated, visibleIndex)
    }

    private fun renderRows() {
        val selected = artifactList.selectedValue?.coordinates
        // 过滤开关只在类名结果里可见。不可见时不参与过滤：
        // 否则“设置里勾过近似结果”会让隐藏的复选框静默生效，用户无法关闭也无法察觉。
        val hideRelocated = showRelocatedCheck.isVisible && !showRelocatedCheck.isSelected
        val visible = lastRows.filter { !(hideRelocated && it.relocated) }
        artifactModel.replaceAll(visible)

        val index = visible.indexOfFirst { it.coordinates == selected }
        artifactList.selectedIndex = when {
            index >= 0 -> index
            visible.isNotEmpty() -> 0
            else -> -1
        }
    }

    private fun buildStatus(outcome: QueryOutcome, elapsedMs: Long): String = when (outcome.kind) {
        OutcomeKind.KEYWORD ->
            if (outcome.rows.isEmpty()) {
                MavenSearchBundle.message("status.no.results")
            } else {
                val total = outcome.totalFound
                if (total != null && total > outcome.rows.size) {
                    // 区分“只有这么多”和“被 pageSize 截断了”
                    MavenSearchBundle.message(
                        "status.found.paged",
                        outcome.rows.size,
                        total,
                        elapsedMs,
                    )
                } else {
                    MavenSearchBundle.message("status.found", outcome.rows.size, elapsedMs)
                }
            }

        OutcomeKind.CLASS -> when {
            outcome.degraded && outcome.exactCount == 0 ->
                MavenSearchBundle.message("status.class.degraded.none")

            outcome.degraded ->
                MavenSearchBundle.message(
                    "status.class.degraded.found",
                    outcome.exactCount,
                    elapsedMs,
                )

            outcome.exactCount > 0 -> buildString {
                append(MavenSearchBundle.message("status.class.found", outcome.exactCount, elapsedMs))
                if (outcome.relocatedCount > 0) {
                    append(MavenSearchBundle.message("status.separator"))
                    append(MavenSearchBundle.message("status.class.hidden", outcome.relocatedCount))
                }
            }

            outcome.relocatedCount > 0 ->
                MavenSearchBundle.message("status.class.no.exact", outcome.relocatedCount)

            else -> MavenSearchBundle.message("status.class.no.hits")
        }
    }

    /**
     * 清空缓存并重跑当前搜索。
     *
     * 缓存 TTL 之前是硬编码且没有任何手动入口：刚发布的版本在 5 分钟内查不到，
     * 用户只能重启 IDE。这是那条自救路径。
     */
    private fun refreshResults() {
        service.clearCache()
        val text = queryField.text.trim()
        if (text.isEmpty()) {
            flashStatus(MavenSearchBundle.message("status.cacheCleared"))
            return
        }
        flashStatus(MavenSearchBundle.message("status.cacheCleared"))
        // 刷新是用户明确要求重来一次，必须真的重发，不受"同一查询连击"的抑制
        startSearch(force = true)
    }

    /** 还有未取回的命中时才显示“加载更多”。 */
    private fun updateLoadMoreButton() {
        val total = keywordTotal
        val query = keywordQuery
        loadMoreButton.isVisible = total != null && query != null && lastRows.size < total
        loadMoreButton.isEnabled = loadMoreButton.isVisible
    }

    /**
     * 追加下一页。
     *
     * offset 之前只有接口支持、UI 永远只取第一页；现在按已取回条数继续请求，
     * 并把结果追加到现有列表（去重，避免索引分页漂移造成重复行）。
     */
    private fun loadMoreResults() {
        val query = keywordQuery ?: return
        val already = lastRows.size
        loadMoreButton.isEnabled = false
        persistentStatus = MavenSearchBundle.message("status.loadingMore")
        restoreStatus()

        uiScope.launch {
            val page = try {
                service.searchArtifacts(query, settings.pageSize, offset = already)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(e)
                // 翻页失败时已有结果还在框里，阶段不能停在 FAILED
                resultsPhase = ResultsPhase.RESULTS
                updateResultsPlaceholder()
                updateLoadMoreButton()
                return@launch
            }

            val known = lastRows.map { it.coordinates }.toSet()
            val appended = page.docs
                .filter { it.coordinates !in known }
                .map { it.toKeywordRow() }
            lastRows = lastRows + appended
            keywordTotal = page.totalFound ?: keywordTotal
            renderRows()
            resultsPhase = if (lastRows.isEmpty()) ResultsPhase.NO_RESULTS else ResultsPhase.RESULTS
            updateResultsPlaceholder()
            persistentStatus = MavenSearchBundle.message(
                "status.found.paged",
                lastRows.size,
                keywordTotal ?: lastRows.size,
                0,
            )
            restoreStatus()
            updateLoadMoreButton()
        }
    }

    /**
     * 进入"搜索中"：清掉上一轮的行，并把结果框、状态栏一起切到进行态。
     *
     * 只改状态栏不够：结果框会一直留着上一次的行，用户在等待期间看到的就是旧结果，
     * 根本判断不出这次输入到底有没有被搜索（类名降级路径要逐条校验 jar，可能等上数秒）。
     */
    private fun showSearching(query: String) {
        resultsPhase = ResultsPhase.SEARCHING
        resultsPhaseQuery = query
        resultsPhaseDetail = ""
        resultsPhaseStartedAt = System.nanoTime()

        // 旧结果必须立刻消失，否则"搜索中"与上一次的命中会同时出现在框里
        lastRows = emptyList()
        keywordQuery = null
        keywordTotal = null
        updateLoadMoreButton()
        showRelocatedCheck.isVisible = false
        artifactModel.removeAll()
        clearVersions()

        persistentStatus = MavenSearchBundle.message("status.searching")
        restoreStatus()
        copyButton.isEnabled = false

        updateResultsPlaceholder()
        resultsProgressTimer.restart()
    }

    /** 本轮落定：停心跳，并保证结果框不会永远停在"搜索中…"。 */
    private fun finishSearching() {
        resultsProgressTimer.stop()
        if (resultsPhase == ResultsPhase.SEARCHING) {
            // 没有被任何结果接手的取消：复位成空态，而不是留一句"搜索中…"
            resultsPhase = if (resultsPhaseQuery.isEmpty()) ResultsPhase.IDLE else ResultsPhase.NO_RESULTS
        }
        updateResultsPlaceholder()
        copyButton.isEnabled = canCopy()
    }

    /**
     * 结果框里那行说明文字的唯一出口。
     *
     * 列表为空时它就是这个框的全部可见内容，所以状态（进行中/空/被过滤/失败）
     * 必须与列表内容由同一处决定；分散写入会出现"框里说没找到、状态栏说找到 3 个"。
     */
    private fun updateResultsPlaceholder() {
        val text = when (resultsPhase) {
            ResultsPhase.IDLE, ResultsPhase.RESULTS ->
                MavenSearchBundle.message("artifact.empty")

            ResultsPhase.SEARCHING -> MavenSearchBundle.message(
                "artifact.searching",
                resultsPhaseQuery,
                elapsedSeconds(),
            )

            ResultsPhase.NO_RESULTS ->
                MavenSearchBundle.message("artifact.no.results", resultsPhaseQuery)

            ResultsPhase.FILTERED ->
                MavenSearchBundle.message("artifact.filtered", lastRows.size)

            ResultsPhase.FAILED ->
                MavenSearchBundle.message("artifact.error", resultsPhaseDetail)

            ResultsPhase.NOTICE -> resultsPhaseDetail
        }
        artifactList.emptyText.text = text
    }

    private fun elapsedSeconds(): String =
        String.format(Locale.ROOT, "%.1f", (System.nanoTime() - resultsPhaseStartedAt) / 1e9)

    // ---------------------------------------------------------------- 版本

    /** O4：160 条版本平铺不好找，按输入串过滤，并可只看 release。 */
    private fun renderVersions() {
        val needle = versionFilterField.text.trim()
        val filtered = allVersions.filter { version ->
            (needle.isEmpty() || version.version.contains(needle, ignoreCase = true)) &&
                (!releasesOnlyCheck.isSelected || version.isRelease)
        }
        // 排序只在用户明确要求时做：metadata 的发布顺序在多分支并行发布时
        // 本就不是版本序，但强行排序也可能把 33.7.2-jre / 33.7.2-android 排错。
        val visible = if (sortVersionsCheck.isSelected) {
            filtered.sortedWith(VersionOrdering)
        } else {
            filtered
        }
        val previous = versionList.selectedValue?.version
        versionModel.replaceAll(visible)
        val index = visible.indexOfFirst { it.version == previous }
        versionList.selectedIndex = when {
            index >= 0 -> index
            visible.isNotEmpty() -> 0
            else -> -1
        }
        updateCopyButton()
    }

    private fun loadVersions(coordinates: ArtifactCoordinates) {
        val generation = ++versionGeneration
        versionJob?.cancel()
        allVersions = emptyList()
        versionModel.removeAll()
        versionHeader.text = MavenSearchBundle.message("version.loading", coordinates.id)
        updateCopyButton()

        versionJob = uiScope.launch {
            val list = try {
                service.listVersions(coordinates)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == versionGeneration) {
                    versionHeader.text =
                        MavenSearchBundle.message("version.failed", e.message ?: "")
                }
                return@launch
            }

            if (generation != versionGeneration) return@launch

            allVersions = list.versions
            versionHeader.text =
                MavenSearchBundle.message("version.header", coordinates.id, list.versions.size)
            renderVersions()
        }
    }

    /**
     * 清空版本区。
     *
     * 这里只允许做“复位”，不允许安装监听器：本方法在每次清空搜索框、
     * 每次取消选中时都会执行，安装监听器会随使用次数线性累积。
     */
    private fun clearVersions() {
        ++versionGeneration
        versionJob?.cancel()
        allVersions = emptyList()
        versionModel.removeAll()
        versionHeader.text = MavenSearchBundle.message("version.header.empty")
        updateCopyButton()
    }

    private fun clearResults() {
        lastRows = emptyList()
        keywordQuery = null
        keywordTotal = null
        updateLoadMoreButton()
        showRelocatedCheck.isVisible = false
        artifactModel.removeAll()
        clearVersions()
        persistentStatus = ""
        restoreStatus()

        // 清空输入框后结果框要回到初始空态，别的阶段（尤其"搜索中"）不能残留
        resultsProgressTimer.stop()
        resultsPhase = ResultsPhase.IDLE
        resultsPhaseQuery = ""
        resultsPhaseDetail = ""
        updateResultsPlaceholder()
    }

    // ---------------------------------------------------------------- 复制

    private fun copySelected() {
        val row = artifactList.selectedValue ?: return
        val version = versionList.selectedValue ?: return
        val format = formatCombo.selectedItem as? DependencyFormat ?: DependencyFormat.MAVEN_XML

        val snippet = try {
            DependencySnippetBuilder.build(row.coordinates, version.version, format)
        } catch (e: IllegalArgumentException) {
            // 坐标来自远端索引，属于脏数据而非用户操作错误：
            // 弹通知太吵，降级为状态栏灰字提示，并禁用复制按钮。
            persistentStatus = MavenSearchBundle.message("status.snippet.unsafe", e.message ?: "")
            restoreStatus()
            updateCopyButton()
            return
        }

        CopyPasteManager.getInstance().setContents(StringSelection(snippet))
        settings.defaultFormat = format.name
        flashStatus(
            MavenSearchBundle.message(
                "status.copied",
                "${row.coordinates.id}:${version.version}",
            ),
        )
    }

    private fun canCopy(): Boolean =
        artifactList.selectedValue != null && versionList.selectedValue != null

    private fun updateCopyButton() {
        copyButton.isEnabled = canCopy()
    }

    private fun flashStatus(message: String) {
        statusLabel.text = message
        // 固定绿色在暗色主题下对比度很差；用主题感知的提示色
        statusLabel.foreground = JBColor.namedColor(
            "MavenSearch.status.successForeground",
            JBColor(0x2E7D32, 0x81C784),
        )
        statusResetTimer.restart()
    }

    private fun restoreStatus() {
        statusLabel.text = persistentStatus
        statusLabel.foreground = JBColor.GRAY
    }

    private fun showError(error: Exception) {
        val message = error.message ?: error.javaClass.simpleName
        persistentStatus = MavenSearchBundle.message("status.error", message)
        restoreStatus()

        // 失败时结果框同样是空的：只说"输入关键词开始搜索"会让用户以为搜索没发出去
        resultsPhase = ResultsPhase.FAILED
        resultsPhaseDetail = message
        updateResultsPlaceholder()

        NotificationGroupManager.getInstance()
            .getNotificationGroup("Maven Search")
            .createNotification(
                MavenSearchBundle.message("notification.title"),
                message,
                NotificationType.WARNING,
            )
            .notify(project)
    }

    // ---------------------------------------------------------------- 初始化

    private fun configureWidgets() {
        queryField.emptyText.text = MavenSearchBundle.message("search.placeholder")

        searchButton.text = MavenSearchBundle.message("button.search")
        searchButton.toolTipText = MavenSearchBundle.message("button.search.tooltip")
        // 空输入时没什么可搜的；打字过程中这个状态会跟着更新
        searchButton.isEnabled = false

        sourceCombo.renderer = listCellRenderer<SourceItem> { it?.displayName ?: "" }
        modeCombo.renderer = listCellRenderer<SearchMode> { it?.let { mode -> modeLabel(mode) }.orEmpty() }
        formatCombo.renderer =
            listCellRenderer<DependencyFormat> { it?.let { format -> formatLabel(format) }.orEmpty() }

        SearchMode.entries.forEach { modeCombo.addItem(it) }
        modeCombo.selectedItem = SearchMode.AUTO

        DependencyFormat.entries.forEach { formatCombo.addItem(it) }
        formatCombo.selectedItem = runCatching {
            DependencyFormat.valueOf(settings.defaultFormat)
        }.getOrDefault(DependencyFormat.MAVEN_XML)

        artifactList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        artifactList.cellRenderer = ArtifactCellRenderer()
        // 初始空态也走统一出口，避免这里和阶段切换各写一处、两边说法不一致
        updateResultsPlaceholder()

        versionList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        versionList.cellRenderer = VersionCellRenderer()
        versionList.emptyText.text = MavenSearchBundle.message("version.empty")

        versionHeader.text = MavenSearchBundle.message("version.header.empty")
        statusLabel.foreground = JBColor.GRAY
        intentLabel.foreground = JBColor.GRAY

        // 版本区控件与监听器只在这里安装一次；clearVersions() 每次选中变化都会跑，
        // 放那里会导致监听器随使用次数累积，每按一个键触发 N 次全量渲染。
        versionFilterField.emptyText.text = MavenSearchBundle.message("version.filter.placeholder")
        versionFilterField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = renderVersions()
            override fun removeUpdate(e: DocumentEvent) = renderVersions()
            override fun changedUpdate(e: DocumentEvent) = renderVersions()
        })
        releasesOnlyCheck.text = MavenSearchBundle.message("version.filter.releaseOnly")
        releasesOnlyCheck.addActionListener { renderVersions() }
        sortVersionsCheck.text = MavenSearchBundle.message("version.sort")
        sortVersionsCheck.addActionListener { renderVersions() }

        showRelocatedCheck.text = MavenSearchBundle.message("checkbox.show.relocated")
        showRelocatedCheck.isSelected = settings.showRelocatedClassMatches
        showRelocatedCheck.isVisible = false

        copyButton.text = MavenSearchBundle.message("button.copy")
        copyButton.isEnabled = false

        loadMoreButton.text = MavenSearchBundle.message("button.loadMore")
        loadMoreButton.isVisible = false
        loadMoreButton.addActionListener { loadMoreResults() }

        refreshButton.text = MavenSearchBundle.message("button.refresh")
        refreshButton.toolTipText = MavenSearchBundle.message("button.refresh.tooltip")
        refreshButton.addActionListener { refreshResults() }
    }

    private fun loadSources() {
        val sources = service.availableSources
        sources.forEach { sourceCombo.addItem(SourceItem(it)) }
        if (sources.isEmpty()) return

        val index = sources.indexOfFirst { it.id == settings.sourceId }.coerceAtLeast(0)
        sourceCombo.selectedIndex = index
        settings.sourceId = sources[index].id
        applySourceCapabilities(sources[index].let { SourceItem(it) })
    }

    /**
     * 按数据源能力启用/禁用搜索模式。
     *
     * [dev.felix.mavensearch.source.SourceCapability] 的约定是“UI 据此禁用不支持的模式”，
     * 之前 UI 从不读取，新增不支持类名反查的数据源会在运行期抛 IllegalStateException。
     */
    private fun applySourceCapabilities(item: SourceItem) {
        val capabilities = item.capabilities
        // removeAllItems/addItem 会逐个触发已安装的 ActionListener。
        // 重建期间先摘掉监听，由调用方在重建后决定是否真的需要搜索。
        val listeners = modeCombo.actionListeners
        listeners.forEach { modeCombo.removeActionListener(it) }
        try {
            val supported = SearchMode.entries.filter { mode ->
                when (mode) {
                    SearchMode.CLASS -> SourceCapability.CLASS_SEARCH in capabilities
                    else -> SourceCapability.KEYWORD_SEARCH in capabilities
                }
            }
            val previous = modeCombo.selectedItem as? SearchMode
            modeCombo.removeAllItems()
            supported.forEach { modeCombo.addItem(it) }
            modeCombo.selectedItem = when {
                previous != null && previous in supported -> previous
                SearchMode.AUTO in supported -> SearchMode.AUTO
                else -> supported.firstOrNull()
            }
            modeCombo.isEnabled = supported.size > 1
        } finally {
            listeners.forEach { modeCombo.addActionListener(it) }
        }
    }

    private fun installListeners() {
        queryField.document.addDocumentListener(object : DocumentListener {
            // 打字只更新意图提示，不发请求、不动结果框。
            override fun insertUpdate(e: DocumentEvent) = onQueryEdited()

            override fun removeUpdate(e: DocumentEvent) = onQueryEdited()

            override fun changedUpdate(e: DocumentEvent) = onQueryEdited()
        })

        sourceCombo.addActionListener {
            if (initializing) return@addActionListener
            val item = sourceCombo.selectedItem as? SourceItem ?: return@addActionListener
            settings.sourceId = item.source.id
            // 能力声明决定哪些模式可用：不再等到 searchByClassName 里 check() 才炸
            applySourceCapabilities(item)
            // 换数据源只改变"下次搜索怎么搜"，不自动发请求、不动结果框。
            // 结果框的内容永远对应用户明确发起的那一次搜索。
            updateIntentHint()
        }

        modeCombo.addActionListener {
            if (initializing) return@addActionListener
            updateIntentHint()
        }

        artifactList.addListSelectionListener { event ->
            if (event.valueIsAdjusting) return@addListSelectionListener
            updateCopyButton()
            val row = artifactList.selectedValue
            if (row != null) loadVersions(row.coordinates) else clearVersions()
        }

        versionList.addListSelectionListener { updateCopyButton() }
        copyButton.addActionListener { copySelected() }

        showRelocatedCheck.addActionListener {
            if (initializing) return@addActionListener
            settings.showRelocatedClassMatches = showRelocatedCheck.isSelected
            renderRows()
            // 全部命中被这个开关隐藏时，框里必须说明是被过滤掉的，而不是"没有找到"
            if (lastRows.isNotEmpty()) {
                resultsPhase = if (artifactModel.size > 0) ResultsPhase.RESULTS else ResultsPhase.FILTERED
                updateResultsPlaceholder()
            }
        }
    }

    private fun installKeyBindings() {
        // 回车是搜索的唯一键盘入口，与搜索按钮完全等价
        queryField.addActionListener { startSearch() }
        searchButton.addActionListener { startSearch() }
        // 清空输入是用户明确的"重来"信号：文字清掉，结果框也回到空态。
        // 光清文字会把上一次的结果留在框里，看起来像是清空没生效。
        queryField.registerKeyboardAction(
            {
                queryField.text = ""
                startSearch()
            },
            KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
            JComponent.WHEN_FOCUSED,
        )

        val copyAction = object : AbstractAction() {
            override fun actionPerformed(event: ActionEvent) = copySelected()
        }
        versionList.actionMap.put("mavenSearch.copy", copyAction)
        versionList.inputMap.put(
            KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0),
            "mavenSearch.copy",
        )
        versionList.inputMap.put(
            KeyStroke.getKeyStroke(
                KeyEvent.VK_C,
                Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx,
            ),
            "mavenSearch.copy",
        )

        versionList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount == 2) copySelected()
            }
        })
    }

    /**
     * 输入框内容变化的唯一处理点。
     *
     * 打字本身不搜索：只刷新"这次输入会被解释成什么"的提示和搜索按钮的可用性。
     * 结果框保持原样，直到用户按下搜索按钮或回车——这样框里的内容永远对应用户
     * 明确发起的那一次搜索。
     */
    private fun onQueryEdited() {
        updateIntentHint()
        // 空输入没得搜；按钮状态跟着输入走，用户不必按一次才知道不能搜
        searchButton.isEnabled = queryField.text.trim().isNotEmpty()

        // 关键：这里不碰结果框，也不取消在途请求。
        // 结果框的内容始终对应"最近一次被触发的搜索"，这是用户能依赖的唯一不变式。
        // 若在这里清空，全选重打会先经过空文本，框会先闪成空态再停在那儿等回车；
        // 若在这里取消，用户清空输入后框会卡在半截的"搜索中"文案上。
        // 想让框回到空态，回车/搜索按钮在空输入下就会做到（见 startSearch 的空分支）。
    }

    private fun updateIntentHint(intent: QueryIntent? = null) {
        val text = queryField.text.trim()
        val mode = modeCombo.selectedItem as? SearchMode ?: SearchMode.AUTO
        val effective = intent ?: if (text.isEmpty()) null else resolveIntent(text, mode)

        intentLabel.text = when {
            text.isEmpty() -> ""
            mode == SearchMode.CLASS && !text.contains('.') ->
                MavenSearchBundle.message("intent.class.needs.fqcn")

            mode == SearchMode.COORDINATES && QueryClassifier.coordinatesOrNull(text) == null ->
                MavenSearchBundle.message("intent.coordinates.invalid")

            effective is QueryIntent.ClassName ->
                MavenSearchBundle.message("intent.class", effective.fqcn)

            effective is QueryIntent.Coordinates ->
                MavenSearchBundle.message("intent.coordinates", effective.value.id)

            else -> ""
        }
    }

    private fun buildComponent(): JComponent {
        val searchRow = JPanel(BorderLayout(6, 0)).apply {
            add(queryField, BorderLayout.CENTER)
            // 搜索按钮紧贴输入框：它是主要的执行动作，放进右下角的动作组会离输入太远
            add(searchButton, BorderLayout.EAST)
        }

        val modeRow = JPanel(BorderLayout(6, 0)).apply {
            add(modeCombo, BorderLayout.WEST)
            add(intentLabel, BorderLayout.CENTER)
            add(sourceCombo, BorderLayout.EAST)
        }

        val north = JPanel(BorderLayout(0, 4)).apply {
            border = JBUI.Borders.empty(0, 0, 6, 0)
            add(searchRow, BorderLayout.NORTH)
            add(modeRow, BorderLayout.CENTER)
        }

        val versionFilterRow = JPanel(BorderLayout(6, 0)).apply {
            add(versionFilterField, BorderLayout.CENTER)
            add(releasesOnlyCheck, BorderLayout.WEST)
            add(sortVersionsCheck, BorderLayout.EAST)
        }
        val lowerTop = JPanel(BorderLayout(0, 4)).apply {
            add(versionHeader, BorderLayout.NORTH)
            add(versionFilterRow, BorderLayout.CENTER)
        }
        val lower = JPanel(BorderLayout()).apply {
            add(lowerTop, BorderLayout.NORTH)
            add(JBScrollPane(versionList), BorderLayout.CENTER)
        }

        splitter.firstComponent = JBScrollPane(artifactList)
        splitter.secondComponent = lower

        val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            add(refreshButton)
            add(loadMoreButton)
            add(showRelocatedCheck)
            add(formatCombo)
            add(copyButton)
        }

        val south = JPanel(BorderLayout(6, 0)).apply {
            border = JBUI.Borders.empty(6, 0, 0, 0)
            add(statusLabel, BorderLayout.CENTER)
            add(actions, BorderLayout.EAST)
        }

        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(6)
            add(north, BorderLayout.NORTH)
            add(splitter, BorderLayout.CENTER)
            add(south, BorderLayout.SOUTH)
        }
    }

    private fun modeLabel(mode: SearchMode): String = when (mode) {
        SearchMode.AUTO -> MavenSearchBundle.message("mode.auto")
        SearchMode.KEYWORD -> MavenSearchBundle.message("mode.keyword")
        SearchMode.COORDINATES -> MavenSearchBundle.message("mode.coordinates")
        SearchMode.CLASS -> MavenSearchBundle.message("mode.class")
    }

    private fun formatLabel(format: DependencyFormat): String = when (format) {
        DependencyFormat.MAVEN_XML -> MavenSearchBundle.message("format.maven")
        DependencyFormat.GRADLE_GROOVY -> MavenSearchBundle.message("format.groovy")
        DependencyFormat.GRADLE_KOTLIN -> MavenSearchBundle.message("format.kotlin")
        DependencyFormat.PLAIN -> MavenSearchBundle.message("format.plain")
    }

    override fun dispose() {
        statusResetTimer.stop()
        // 心跳不随 uiScope 一起消亡：它挂在 Swing Timer 上，面板销毁后仍会回调
        resultsProgressTimer.stop()
        uiScope.cancel()
    }

    private enum class OutcomeKind { KEYWORD, CLASS }

    /**
     * 结果框当前处在哪个阶段。
     *
     * 结果框同时承担"进行中提示"和"结果列表"两个职责，阶段必须显式记录：
     * 列表为空时，空态文字就是这个框的全部内容，靠列表状态反推阶段是推不出来的。
     */
    private enum class ResultsPhase {
        /** 还没搜索过，或输入框被清空 */
        IDLE,
        /** 请求已发出，等结果 */
        SEARCHING,
        /** 列表里有行 */
        RESULTS,
        /** 请求成功但索引没有任何命中 */
        NO_RESULTS,
        /** 有命中，但全部被过滤条件挡掉 */
        FILTERED,
        /** 请求失败 */
        FAILED,
        /** 没有发起请求，直接提示原因（如类名模式要求全限定名） */
        NOTICE,
    }

    private data class QueryOutcome(
        val rows: List<ArtifactRow>,
        val exactCount: Int,
        val relocatedCount: Int,
        val kind: OutcomeKind,
        val degraded: Boolean = false,
        val fqcn: String? = null,
        /** 索引报告的命中总数；null 表示数据源不提供。 */
        val totalFound: Int? = null,
        /** 关键词搜索的原始查询串，用于“加载更多”。 */
        val query: String? = null,
    )

    private companion object {
        const val MAX_AUTO_VERIFY = 5
    }
}