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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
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
    /** 关键词搜索已取回的条数与索引报告的总数，用于“加载更多”。 */
    private var keywordQuery: String? = null
    private var keywordTotal: Int? = null
    private var allVersions: List<ArtifactVersion> = emptyList()
    private var persistentStatus: String = ""
    private var initializing = true

    private val statusResetTimer = Timer(2000) { restoreStatus() }.apply { isRepeats = false }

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

    private fun scheduleSearch(immediate: Boolean) {
        val text = queryField.text.trim()
        val generation = ++searchGeneration
        searchJob?.cancel()
        verificationJob?.cancel()

        if (text.isEmpty()) {
            clearResults()
            updateIntentHint(null)
            return
        }

        val mode = modeCombo.selectedItem as? SearchMode ?: SearchMode.AUTO
        val intent = resolveIntent(text, mode)
        updateIntentHint(intent)

        if (mode == SearchMode.CLASS && !text.contains('.')) {
            clearResults()
            persistentStatus = MavenSearchBundle.message("status.class.needs.fqcn")
            restoreStatus()
            return
        }

        val delayMs = if (immediate) 0L else settings.debounceMs.coerceAtLeast(0).toLong()

        searchJob = uiScope.launch {
            delay(delayMs)
            setSearching(true)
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
                if (generation == searchGeneration) setSearching(false)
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
        scheduleSearch(immediate = true)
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

    private fun setSearching(busy: Boolean) {
        if (busy) {
            persistentStatus = MavenSearchBundle.message("status.searching")
            restoreStatus()
        }
        copyButton.isEnabled = !busy && canCopy()
    }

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
        artifactList.emptyText.text = MavenSearchBundle.message("artifact.empty")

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
        // removeAllItems/addItem 会逐个触发已安装的 ActionListener，
        // 每次都会 scheduleSearch(immediate=true)。重建期间先摘掉监听，
        // 由调用方在重建后决定是否真的需要搜索。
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
            override fun insertUpdate(e: DocumentEvent) = scheduleSearch(immediate = false)
            override fun removeUpdate(e: DocumentEvent) = scheduleSearch(immediate = false)
            override fun changedUpdate(e: DocumentEvent) = scheduleSearch(immediate = false)
        })

        sourceCombo.addActionListener {
            if (initializing) return@addActionListener
            val item = sourceCombo.selectedItem as? SourceItem ?: return@addActionListener
            settings.sourceId = item.source.id
            // 能力声明决定哪些模式可用：不再等到 searchByClassName 里 check() 才炸
            applySourceCapabilities(item)
            scheduleSearch(immediate = true)
        }

        modeCombo.addActionListener {
            if (initializing) return@addActionListener
            updateIntentHint()
            scheduleSearch(immediate = true)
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
        }
    }

    private fun installKeyBindings() {
        // 搜索框里按 Enter 跳过防抖，立即搜索
        queryField.addActionListener { scheduleSearch(immediate = true) }
        queryField.registerKeyboardAction(
            { queryField.text = "" },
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
            add(sourceCombo, BorderLayout.EAST)
        }

        val modeRow = JPanel(BorderLayout(6, 0)).apply {
            add(modeCombo, BorderLayout.WEST)
            add(intentLabel, BorderLayout.CENTER)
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
        uiScope.cancel()
    }

    private enum class OutcomeKind { KEYWORD, CLASS }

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