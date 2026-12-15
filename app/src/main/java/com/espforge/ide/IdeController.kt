package com.espforge.ide

import android.annotation.SuppressLint
import android.net.Uri
import android.util.Base64
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.espforge.ide.editor.EditorBridge
import com.espforge.ide.ext.LangSpec
import com.espforge.ide.ext.Languages
import com.espforge.ide.fs.FileNode
import com.espforge.ide.fs.Project
import com.espforge.ide.fs.Projects
import com.espforge.ide.fs.Workspace
import com.espforge.ide.run.Toolchain
import com.espforge.ide.term.TerminalSession
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

const val TERMINAL_TAB = "terminal"
const val BUILD_TAB = "build"
const val FLASH_TAB = "flash"
const val DEBUG_TAB = "debug"
const val GIT_TAB = "git"

@SuppressLint("SetJavaScriptEnabled")
class IdeController(private val activity: MainActivity) {

    // ---------------------------------------------------------------- 工程
    var project by mutableStateOf<Project?>(null)
        private set
    var projects by mutableStateOf<List<Project>>(emptyList())
        private set
    var expanded by mutableStateOf<Set<String>>(emptySet())
        private set

    // ---------------------------------------------------------------- 文件
    var files by mutableStateOf<List<FileNode>>(emptyList())
        private set
    var tabs by mutableStateOf<List<File>>(emptyList())
        private set
    var active by mutableStateOf<File?>(null)
        private set
    var activeLang by mutableStateOf<LangSpec?>(null)
        private set
    var dirty by mutableStateOf(false)
        private set

    // ---------------------------------------------------------------- UI
    var showTerminal by mutableStateOf(true)
    var showSidebar by mutableStateOf(true)

    /** 编辑区是否持有焦点：键盘弹出时只有编辑区需要让位，终端里输入时不能把终端藏起来 */
    var editorFocused by mutableStateOf(false)

    /**
     * 底部面板（终端/串口）里的 WebView 是否拿到了焦点。
     * 为 true 且键盘弹出时，UI 会把整个底部面板抬到键盘上方 ——
     * 编辑器/搜索框获得焦点时不动，保持「键盘直接盖住、不挤压编辑区」的约定。
     */
    var dockImeFocused by mutableStateOf(false)
    var bottomTab by mutableStateOf(TERMINAL_TAB)
    var terminalHeight by mutableStateOf(260)
    var statusLine by mutableStateOf("就绪")
    var dialog by mutableStateOf<String?>(null)
    var dialogTarget by mutableStateOf<File?>(null)
    var toast by mutableStateOf<String?>(null)

    var pendingExport: File? = null

    var editorView: WebView? = null
    var terminalView: WebView? = null
    private var editorReady = false
    private var terminalReady = false
    private var savedText: String = ""
    private var liveText: String = ""

    private val pendingTerminal = ByteArrayOutputStream()

    lateinit var session: TerminalSession
        private set

    val editorBridge = EditorBridge(object : EditorBridge.Host {
        override fun onEditorReady() {
            ui {
                editorReady = true
                sendActiveToEditor()
                applyEditorSettings()
                statusLine = "编辑器就绪"
            }
        }

        override fun onEditorChange(text: String) {
            ui {
                liveText = text
                dirty = text != savedText
            }
        }

        override fun onSave(text: String) {
            ui { saveBuffer(text) }
        }

        override fun onRun(text: String) {
            ui {
                saveBuffer(text)
                build()
            }
        }

        override fun onLog(message: String) {
            android.util.Log.i("ESPStudioJS", "js: $message")
            ui { statusLine = message }
        }

        override fun onCommand(id: String) {
            ui { handleCommand(id) }
        }

        override fun onRequestIme() {
            ui { showIme() }
        }

        override fun onLspRequest(payload: String) {
            // clangd 已移除：ESP-IDF 工程不需要语言服务器
        }

        override fun webPreviewUrl(): String = ""

        override fun openPathAt(path: String, line: Int, col: Int) {
            ui {
                val f = File(path)
                if (!f.isFile) {
                    toast = "定义所在文件打不开: " + path
                    return@ui
                }
                open(f)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    js("CP.gotoLine($line,$col)")
                }, 260)
            }
        }

        override fun status(message: String) {
            ui { statusLine = message }
        }

        override fun setPreviewVisible(visible: Boolean) {
            // 网页预览已移除
        }

        override fun onBreakpoints(path: String, linesJson: String) {
            // JS 桥在子线程回调
            ui { onEditorBreakpoints(path, linesJson) }
        }

        override fun openPath(path: String) {
            ui {
                val f = File(path)
                if (f.isFile) open(f)
            }
        }
    })


    // --------------------------------------------------------------- 工程

    fun refreshProjects() {
        projects = Projects.list()
    }

    fun switchProject(p: Project, persist: Boolean = true) {
        if (dirty) saveBuffer(null)
        // 切工程时把还在跑/还在调的东西收掉（断点属于工程，也一并清空）
        if (debugActive) endDebug("已切换工程")
        clearAllBreakpoints()
        project = p
        if (persist) Projects.setCurrent(p.id)
        expanded = setOf(p.dir.absolutePath)
        tabs = emptyList()
        active = null
        activeLang = null
        dirty = false
        savedText = ""
        liveText = ""
        js("CP.clear()")
        refreshProjects()
        refreshTree()
        // 终端切到新工程目录
        restartTerminal(p.dir)
        statusLine = "工程：${p.name}"
    }

    fun createProject(name: String, template: String) {
        val p = Projects.create(name.ifBlank { "未命名工程" }, template)
        refreshProjects()
        switchProject(p)
        val main = File(p.dir, "main/main.c")
        if (main.isFile) open(main)
        toast = "已创建工程 ${p.name}"
    }

    fun renameCurrentProject(name: String) {
        val p = project ?: return
        val oldPath = p.dir.absolutePath
        val updated = Projects.renameProject(p, name)
        val newPath = updated.dir.absolutePath
        project = updated
        if (oldPath != newPath) {
            fun remap(f: File): File =
                if (f.absolutePath.startsWith(oldPath)) File(newPath + f.absolutePath.removePrefix(oldPath)) else f

            tabs = tabs.map { remap(it) }
            active = active?.let { remap(it) }
            expanded = expanded.map {
                if (it.startsWith(oldPath)) newPath + it.removePrefix(oldPath) else it
            }.toSet()
            restartTerminal(updated.dir)
        }
        refreshProjects()
        refreshTree()
        toast = "工程已重命名"
    }

    fun deleteCurrentProject() {
        val p = project ?: return
        Projects.delete(p)
        Projects.setCurrent(null)
        expanded = emptySet()
        tabs = emptyList()
        active = null
        refreshProjects()
        val next = projects.firstOrNull() ?: Projects.create("blink", com.espforge.ide.fs.Templates.BLINK)
        switchProject(next)
        toast = "工程已删除"
    }

    // --------------------------------------------------------------- 文件树

    fun refreshTree() {
        val p = project ?: return
        files = Workspace.visibleTree(p.dir, expanded)
    }

    fun toggleFolder(node: FileNode) {
        if (!node.isDir) return
        val path = node.file.absolutePath
        expanded = if (expanded.contains(path)) expanded - path else expanded + path
        refreshTree()
    }

    fun expandFolder(file: File) {
        expanded = expanded + file.absolutePath
        refreshTree()
    }

    private fun open(file: File) {
        if (file.isDirectory) return
        if (active == file) return
        if (dirty) saveBuffer(null)
        if (!tabs.contains(file)) tabs = tabs + file
        active = file
        activeLang = Languages.forFile(file)
        val text = Workspace.readText(file)
        savedText = text
        liveText = text
        dirty = false
        // 展开父目录链
        var parent = file.parentFile
        val root = project?.dir
        if (root != null) {
            var add = expanded
            while (parent != null && parent.absolutePath.startsWith(root.absolutePath)) {
                add = add + parent.absolutePath
                parent = parent.parentFile
            }
            if (add != expanded) {
                expanded = add
                refreshTree()
            }
        }
        sendActiveToEditor()
    }

    fun openFile(file: File) = open(file)

    fun closeTab(file: File) {
        // 关掉正在编辑且有改动的标签前先落盘，别把改动丢了
        if (file == active && dirty) saveBuffer(null)
        tabs = tabs.filter { it != file }
        if (active == file) {
            val next = tabs.lastOrNull()
            active = null
            if (next != null) open(next) else {
                activeLang = null
                js("CP.clear()")
            }
        }
    }

    private fun sendActiveToEditor() {
        val f = active ?: return
        val lang = activeLang ?: Languages.forFile(f)
        val text = liveText.takeIf { dirty } ?: savedText
        if (!editorReady) return
        val root = project?.dir ?: f.parentFile
        val rel = Workspace.relativePath(root, f)
        val payload = JSONObject()
            .put("path", rel)
            .put("language", lang.monaco)
            .put("content", text)
            .put("absPath", f.absolutePath)
        js("CP.load($payload)")
        // 编辑器是断点的展示端：切文件后把 Kotlin 侧记录的断点推下去
        pushBreakpointsFor(rel)
        // 暂停在别的文件时切回来，恢复暂停行高亮
        if (debugActive && debugPaused && debugFileRel == rel && debugLine > 0) {
            js("CP.setDebugLine($debugLine,true)")
        }
        statusLine = "${lang.name} · ${f.name}"
    }

    private fun saveBuffer(text: String?) {
        val f = active ?: return
        val content = text ?: liveText
        try {
            Workspace.writeText(f, content)
            savedText = content
            liveText = content
            dirty = false
            statusLine = "已保存 ${f.name}"
        } catch (t: Throwable) {
            toast = "保存失败: ${t.message}"
        }
    }

    // --------------------------------------------------------------- 节点操作

    fun createNode(parent: File, name: String, isDir: Boolean) {
        if (name.isBlank()) return
        try {
            val root = project?.dir ?: return
            if (!Workspace.isUnder(parent, root)) return
            if (isDir) {
                val d = Workspace.createDir(parent, name)
                expandFolder(d)
            } else {
                val f = Workspace.createFile(parent, name)
                expandFolder(parent)
                refreshTree()
                open(f)
            }
            refreshTree()
            statusLine = "已创建 $name"
        } catch (t: Throwable) {
            toast = "创建失败: ${t.message}"
        }
    }

    fun renameNode(file: File, newName: String) {
        try {
            val renamed = Workspace.rename(file, newName)
            if (renamed == null) {
                toast = "重命名失败：名称重复或非法"
                return
            }
            // 重命名文件夹时，里面的已打开文件也要跟着改路径
            fun remap(f: File): File =
                if (Workspace.isUnder(f, file)) File(renamed, f.relativeTo(file).path) else f

            tabs = tabs.map { remap(it) }
            active = active?.let { remap(it) }
            activeLang = active?.let { Languages.forFile(it) } ?: activeLang
            expanded = expanded.map {
                if (it == file.absolutePath || Workspace.isUnder(File(it), file)) {
                    renamed.absolutePath + it.removePrefix(file.absolutePath)
                } else it
            }.toSet()
            refreshTree()
            statusLine = "已重命名为 ${renamed.name}"
        } catch (t: Throwable) {
            toast = "重命名失败: ${t.message}"
        }
    }

    fun deleteNode(file: File) {
        try {
            Workspace.deleteRecursively(file)
            tabs = tabs.filter { !Workspace.isUnder(it, file) }
            if (active != null && Workspace.isUnder(active!!, file)) {
                active = null
                activeLang = null
                js("CP.clear()")
                dirty = false
                savedText = ""
                liveText = ""
            }
            refreshTree()
            statusLine = "已删除 ${file.name}"
        } catch (t: Throwable) {
            toast = "删除失败: ${t.message}"
        }
    }

    // --------------------------------------------------------------- 移动

    /** 工程内所有文件夹（含根目录），用于"移动到文件夹"选择器 */
    fun allFolders(): List<File> {
        val root = project?.dir ?: return emptyList()
        val out = ArrayList<File>()
        fun walk(dir: File, depth: Int) {
            out.add(dir)
            if (depth >= 6) return
            Workspace.children(dir).filter { it.isDirectory }.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
        return out
    }

    fun moveNode(src: File, destDir: File) {
        val root = project?.dir ?: return
        if (!destDir.isDirectory) {
            toast = "目标不是文件夹"
            return
        }
        if (!Workspace.isUnder(src, root) || !Workspace.isUnder(destDir, root)) {
            toast = "只能在当前工程内移动"
            return
        }
        if (Workspace.isUnder(destDir, src)) {
            toast = "不能移动到自身或自己的子文件夹里"
            return
        }
        if (src.parentFile?.absolutePath == destDir.absolutePath) return

        val target = File(destDir, src.name)
        if (target.exists()) {
            toast = "目标文件夹里已有同名项"
            return
        }
        var ok = false
        try {
            ok = src.renameTo(target)
        } catch (_: Throwable) {
        }
        if (!ok) {
            try {
                copyRecursive(src, target)
                Workspace.deleteRecursively(src)
                ok = true
            } catch (t: Throwable) {
                toast = "移动失败: ${t.message}"
                return
            }
        }
        if (!ok) {
            toast = "移动失败"
            return
        }

        fun remap(f: File): File =
            if (Workspace.isUnder(f, src)) File(target, f.relativeTo(src).path) else f

        tabs = tabs.map { remap(it) }
        active = active?.let { remap(it) }
        activeLang = active?.let { Languages.forFile(it) } ?: activeLang
        expanded = expanded.map {
            if (it == src.absolutePath || Workspace.isUnder(File(it), src)) {
                target.absolutePath + it.removePrefix(src.absolutePath)
            } else it
        }.toSet()
        expandFolder(destDir)
        refreshTree()
        toast = "已移动到 " + (if (destDir == root) "工程根目录" else destDir.name)
    }

    private fun copyRecursive(src: File, dst: File) {
        if (src.isDirectory) {
            dst.mkdirs()
            src.listFiles()?.forEach { copyRecursive(it, File(dst, it.name)) }
        } else {
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = false)
        }
    }

    // ----------------------------------------------------------- ESP32 构建

    var chip by mutableStateOf("esp32")
        private set
    var building by mutableStateOf(false)
        private set
    var buildLog by mutableStateOf("")
        private set
    var buildOk by mutableStateOf<Boolean?>(null)
        private set
    var buildInfo by mutableStateOf("就绪")
        private set
    var packReady by mutableStateOf(false)
        private set
    var packStatus by mutableStateOf("")
        private set
    var packBusy by mutableStateOf(false)
        private set
    private var buildThread: Thread? = null
    private val buildBuf = StringBuilder()

    val chips = listOf("esp32", "esp32s3")

    fun chipLabel(id: String = chip): String = when (id) {
        "esp32" -> "ESP32"
        "esp32s3" -> "ESP32-S3"
        "esp32s2" -> "ESP32-S2"
        "esp32c3" -> "ESP32-C3"
        "esp32c6" -> "ESP32-C6"
        else -> id.uppercase()
    }

    fun refreshPack() {
        Toolchain.pruneOldMarkers()
        packReady = Toolchain.isReady()
        packStatus = if (!packReady) {
            val miss = Toolchain.missing()
            if (miss.isEmpty()) "资源包不完整" else "缺少：" + miss.joinToString("、")
        } else {
            Toolchain.packSummary()
        }
        // 资源包已经解压但还没整理好（上次中途失败、或 tar 侧载的包没有 .ok 标记）
        // → 后台补一次 finalizePack：权限、glibc 垫片、6 项内容修补、.ok 标记
        if (!packReady && File(Toolchain.root, "manifest.json").isFile) {
            Thread({
                val ok = Toolchain.finalizePack { msg -> ui { packStatus = msg } }
                ui {
                    packReady = ok && Toolchain.isReady()
                    if (packReady) {
                        packStatus = Toolchain.packSummary()
                        appendBuild("资源包已整理就绪")
                    }
                }
            }, "pack-finalize").start()
        }
    }

    fun importPack(uri: Uri) {
        if (packBusy) return
        packBusy = true
        packStatus = "准备导入…"
        Thread({
            val ok = Toolchain.importPack(uri) { msg -> ui { packStatus = msg } }
            ui {
                packBusy = false
                refreshPack()
                toast = if (ok) "资源包已安装" else packStatus
            }
        }, "pack-import").start()
    }

    /** 拉起系统文件选择器导入资源包 */
    fun pickPack() {
        activity.launchPackImport()
    }

    /**
     * 侧载路径：/sdcard/Android/data/<pkg>/files/pack.zip 存在时直接导入，
     * 不用走文件选择器（adb push 之后可以在界面里点这个）。
     */
    fun externalPackFile(): File? {
        val dir = activity.getExternalFilesDir(null) ?: return null
        val f = File(dir, "pack.zip")
        return if (f.isFile) f else null
    }

    fun importSideLoadedPack() {
        val f = externalPackFile()
        if (f == null) {
            toast = "没找到 " + (activity.getExternalFilesDir(null)?.absolutePath ?: "外部目录") + "/pack.zip"
            return
        }
        if (packBusy) return
        packBusy = true
        packStatus = "准备导入…"
        Thread({
            val ok = Toolchain.importPack(f) { msg -> ui { packStatus = msg } }
            ui {
                packBusy = false
                refreshPack()
                toast = if (ok) "资源包已安装" else packStatus
            }
        }, "pack-import").start()
    }

    fun chooseChip(id: String) {
        chip = id
        settingsPrefs.edit().putString("chip", id).apply()
        val cfg = project?.let { projectTarget(it.dir) }
        toast = if (cfg != null && cfg != id) {
            "目标芯片：" + chipLabel(id) + "（下次构建会切换目标并重建 build/）"
        } else {
            "目标芯片：" + chipLabel(id)
        }
    }

    /** 读工程 sdkconfig 里记录的目标芯片；没有 sdkconfig 就返回 null */
    private fun projectTarget(dir: java.io.File): String? = try {
        val f = java.io.File(dir, "sdkconfig")
        if (!f.isFile) {
            null
        } else {
            f.readLines().firstOrNull { it.startsWith("CONFIG_IDF_TARGET=") }
                ?.substringAfter('=')?.trim()?.trim('"')
        }
    } catch (_: Throwable) {
        null
    }

    private fun appendBuild(line: String) {
        buildBuf.append(line).append('\n')
        if (buildBuf.length > 500_000) buildBuf.delete(0, buildBuf.length - 400_000)
        buildLog = buildBuf.toString()
    }

    /** 运行 idf.py build；输出实时进「构建」面板 */
    fun build() {
        if (building) return
        val p = project ?: run {
            toast = "先新建一个工程"
            return
        }
        saveBuffer(null)
        building = true
        buildOk = null
        buildBuf.setLength(0)
        buildLog = ""
        buildInfo = "构建中…"
        bottomTab = BUILD_TAB
        showTerminal = true
        val started = System.currentTimeMillis()
        buildThread = Thread({
            // 资源包没整理好就先补一遍，别让用户看到「还没装资源包」的假提示
            var ready = Toolchain.isReady()
            if (!ready) {
                ui { packStatus = "整理资源包…" }
                ready = Toolchain.finalizePack { msg -> ui { packStatus = msg } }
                ui {
                    packReady = ready && Toolchain.isReady()
                    if (packReady) packStatus = Toolchain.packSummary()
                }
            }
            if (!ready) {
                ui {
                    building = false
                    buildOk = false
                    buildInfo = "资源包不完整"
                    appendBuild("── 资源包不完整：$packStatus ──")
                    toast = "资源包不完整，先导入"
                    openDialog("pack")
                }
            } else {
                // 先确认这台设备的 App 进程能不能跑 glibc 工具链（seccomp 可能直接杀进程）
                val blocked = Toolchain.appProcessBlockedReason()
                if (blocked != null) {
                    ui {
                        building = false
                        buildOk = false
                        buildInfo = "本设备不支持 App 内编译"
                        statusLine = buildInfo
                        appendBuild("── 本设备不支持 App 内编译 ──")
                        blocked.lines().forEach { appendBuild(it) }
                        toast = "App 内编译被系统禁止，原因见构建面板"
                    }
                } else {
                    Toolchain.ensureIdfPythonEnv()
                    // 换过目标芯片：sdkconfig 里还是旧目标，必须先 set-target（会重建 sdkconfig 和 build/）
                    var proceed = true
                    val configured = projectTarget(p.dir)
                    if (configured != null && configured != chip) {
                        ui {
                            buildInfo = "切换目标到 " + chipLabel()
                            appendBuild("── 工程原目标是 $configured，切换到 $chip ──")
                            appendBuild("── 会重建 sdkconfig 与 build/，首次构建会慢一些 ──")
                        }
                        val ret = Toolchain.runStreaming(
                            listOf(
                                Toolchain.pythonExe().absolutePath,
                                File(Toolchain.idfPath, "tools/idf.py").absolutePath,
                                "set-target",
                                chip,
                            ),
                            p.dir,
                            Toolchain.env(chip),
                        ) { line -> ui { appendBuild(line) } }
                        if (ret != 0) {
                            proceed = false
                            val secs0 = (System.currentTimeMillis() - started) / 1000
                            ui {
                                building = false
                                buildOk = false
                                buildInfo = "切换目标失败（$ret）· ${secs0}s"
                                statusLine = buildInfo
                                appendBuild("── 目标切换失败 ──")
                                toast = "切换目标芯片失败，详见构建面板"
                            }
                        }
                    }
                    if (proceed) {
                        val code = Toolchain.runStreaming(
                            listOf(
                                Toolchain.pythonExe().absolutePath,
                                File(Toolchain.idfPath, "tools/idf.py").absolutePath,
                                "build",
                            ),
                            p.dir,
                            Toolchain.env(chip),
                        ) { line -> ui { appendBuild(line) } }
                        val secs = (System.currentTimeMillis() - started) / 1000
                        ui {
                            building = false
                            buildOk = code == 0
                            buildInfo = if (code == 0) "构建成功 · ${secs}s" else "构建失败（$code）· ${secs}s"
                            statusLine = buildInfo
                            appendBuild(if (code == 0) "── 构建成功 ──" else "── 构建失败 ──")
                        }
                        if (code == 0) {
                            // 后台预热调试信息（行表/DWARF/位置表/栈帧缓存），点「开始调试」时不用再等
                            try {
                                val elfFile = com.espforge.ide.run.PanicDecoder.findElf(p.dir)
                                val tc = projectTarget(p.dir)?.takeIf { it == "esp32" || it == "esp32s3" } ?: chip
                                if (elfFile != null) {
                                    Thread({
                                        try {
                                            com.espforge.ide.run.ElfDebugInfo(tc, elfFile, p.dir).prepare {}
                                        } catch (_: Throwable) {
                                        }
                                    }, "dbg-prewarm").start()
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            }
        }, "esp-build").also { it.start() }
    }

    fun stopBuild() {
        Toolchain.cancel()
        building = false
        buildOk = null
        buildInfo = "已中断"
        appendBuild("── 已中断 ──")
    }

    fun cleanBuild() {
        if (building) return
        val p = project ?: return
        buildBuf.setLength(0)
        val code = Toolchain.runStreaming(
            listOf(
                Toolchain.pythonExe().absolutePath,
                File(Toolchain.idfPath, "tools/idf.py").absolutePath,
                "fullclean",
            ),
            p.dir,
            Toolchain.env(chip),
        ) { line -> appendBuild(line) }
        buildOk = null
        buildInfo = if (code == 0) "已清理构建目录" else "清理失败（$code）"
    }

    /** 工具链自检：把 python / cmake / gcc 的版本号打出来 */
    fun runSelfCheck() {
        bottomTab = BUILD_TAB
        showTerminal = true
        buildBuf.setLength(0)
        appendBuild("检查工具链…")
        Thread({
            val rows = try {
                Toolchain.selfCheck()
            } catch (t: Throwable) {
                listOf("error" to (t.message ?: "?"))
            }
            ui { rows.forEach { (k, v) -> appendBuild("$k: ${v.ifBlank { "(无输出)" }}") } }
        }, "selfcheck").start()
    }

    // --------------------------------------------------------------- 调试

    var debugActive by mutableStateOf(false)
        private set
    var debugPaused by mutableStateOf(false)
        private set
    var debugBusy by mutableStateOf(false)
        private set
    var debugReason by mutableStateOf("")
    var debugPrep by mutableStateOf("")
        private set
    var debugLine by mutableStateOf(0)
        private set
    var debugVars by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set
    var debugStack by mutableStateOf<List<String>>(emptyList())
        private set
    var debugFunc by mutableStateOf("")
        private set
    var debugFileRel by mutableStateOf<String?>(null)
        private set
    var debugPc by mutableStateOf(0L)
        private set
    var debugNotice by mutableStateOf("")
        private set

    /** 编辑器断点：工程相对路径 → 行号集合（JS 桥同步过来，Kotlin 侧是真源） */
    private val breakpoints = LinkedHashMap<String, MutableSet<Int>>()

    // 调试工作线程：所有 RSP 收发都在这条线程上串行执行
    private val debugExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "esp-debug").apply { isDaemon = true }
    }
    private val debugDetachReq = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var debugger: com.espforge.ide.run.EspDebugger? = null

    /** 「调试」面板里展示的板子信息（探测结果） */
    var boardInfo by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set

    /** 最近一次串口里出现的崩溃 */
    var panicReason by mutableStateOf("")
        private set
    var panicFrames by mutableStateOf<List<com.espforge.ide.run.PanicFrame>>(emptyList())
        private set

    private val serialLineBuf = StringBuilder()

    /** ESP_ERROR_CHECK / assert 的形式：先记 file:line，遇到 func: 再合成一帧 */
    private var pendingPanicFile: String? = null
    private var pendingPanicLine = 0

    private fun projectFilePath(raw: String): String {
        var p = raw.trim().removePrefix("\"").removeSuffix("\"")
        if (p.startsWith("./")) p = p.substring(2)
        val dir = project?.dir
        if (dir != null && !p.startsWith("/")) return File(dir, p).absolutePath
        return p
    }

    fun clearPanic() {
        panicReason = ""
        panicFrames = emptyList()
    }

    /** 打开文件并跳到指定行（崩溃帧点击用） */
    fun openFileAt(path: String, line: Int) {
        val f = File(path)
        if (!f.isFile) {
            toast = "源文件不在工程里：" + File(path).name
            return
        }
        open(f)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            js("CP.gotoLine($line,1)")
        }, 300)
    }

    /**
     * 串口逐行嗅探 panic：Guru Meditation / Backtrace。
     * 抓到 backtrace 就丢到后台线程跑 addr2line，结果同时写进面板和串口。
     */
    private fun scanPanicLine(line: String) {
        val t = line.trim()

        // assert / ESP_ERROR_CHECK 的形式：
        //   file: "./main/main.c" line 28
        //   func: ws_all_init
        if (t.startsWith("file:")) {
            val m = Regex("""line\s+(\d+)""").find(t)
            if (m != null) {
                pendingPanicFile = t.substringAfter("file:").substringBefore(" line").trim()
                pendingPanicLine = m.groupValues[1].toIntOrNull() ?: 0
            }
            return
        }
        if (t.startsWith("func:") && pendingPanicFile != null) {
            val fn = t.substringAfter("func:").trim().takeIf { it.isNotEmpty() }
            val frame = com.espforge.ide.run.PanicFrame(
                addr = 0,
                func = fn,
                file = projectFilePath(pendingPanicFile!!),
                line = pendingPanicLine,
            )
            pendingPanicFile = null
            ui {
                panicFrames = panicFrames + frame
                bottomTab = DEBUG_TAB
                statusLine = "崩溃已定位到源码"
            }
            return
        }
        // ESP_ERROR_CHECK failed: xxx 也当成原因
        if (t.startsWith("ESP_ERROR_CHECK failed") || t.startsWith("assert failed")) {
            ui {
                panicReason = t
                statusLine = "检测到崩溃"
            }
            return
        }

        com.espforge.ide.run.PanicDecoder.reasonOf(line)?.let { reason ->
            ui {
                panicReason = reason
                panicFrames = emptyList()
                statusLine = "检测到崩溃"
            }
            return
        }
        val addrs = com.espforge.ide.run.PanicDecoder.addressesOf(line) ?: return
        val p = project ?: return
        val chipNow = chip
        Thread({
            val frames = com.espforge.ide.run.PanicDecoder.symbolize(p.dir, chipNow, addrs)
            ui {
                panicFrames = frames
                bottomTab = DEBUG_TAB
                statusLine = if (frames.any { it.hasSource }) "崩溃已解析" else "崩溃地址无法定位源码"
                if (frames.isNotEmpty()) {
                    val block = buildString {
                        append("\r\n")
                        append("—— 崩溃分析（点击「调试」面板里的帧可跳转）——\r\n")
                        frames.forEachIndexed { i, f -> append("#%-2d %s\r\n".format(i, f.display())) }
                    }
                    val b64 = Base64.encodeToString(block.toByteArray(), Base64.NO_WRAP)
                    try {
                        serialView?.evaluateJavascript("CP.term.write('$b64')", null)
                    } catch (_: Throwable) {
                    }
                }
            }
        }, "panic-decode").start()
    }

    /** 自检：用 ELF 里 app_main 的地址走一遍解码链路 */
    fun testPanicDecode() {
        val p = project ?: run { toast = "先打开一个工程"; return }
        bottomTab = DEBUG_TAB
        showTerminal = true
        Thread({
            try {
                val elf = com.espforge.ide.run.PanicDecoder.findElf(p.dir)
                    ?: throw IllegalStateException("build/ 里没有 .elf")
                val nm = File(Toolchain.xtensaDir(chip), "bin/xtensa-$chip-elf-nm")
                if (!nm.isFile) throw IllegalStateException("工具链里没有 nm")
                val pb = ProcessBuilder(nm.absolutePath, elf.absolutePath).redirectErrorStream(true)
                pb.environment().putAll(Toolchain.env(chip))
                val out = pb.start().inputStream.bufferedReader().readText()
                val line = out.lines().firstOrNull { it.trim().endsWith(" app_main") }
                    ?: throw IllegalStateException("ELF 里找不到 app_main")
                val addr = line.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull(16)
                    ?: throw IllegalStateException("解析地址失败：$line")
                // 走一遍真实的串口行解析（和 panic 时同一个入口）
                val synthetic = "Guru Meditation Error: Core  0 panic'ed (LoadProhibited). Exception was unhandled."
                val backtrace = "Backtrace: 0x%08x:0x3fcebd40 0x%08x:0x3fcebd60".format(addr, addr)
                val parsed = com.espforge.ide.run.PanicDecoder.addressesOf(backtrace)
                    ?: throw IllegalStateException("Backtrace 行解析失败")
                val frames = com.espforge.ide.run.PanicDecoder.symbolize(p.dir, chip, parsed)
                ui {
                    panicReason = synthetic
                    panicFrames = frames
                    statusLine = if (frames.any { it.hasSource }) {
                        "自检通过：行解析 + addr2line 都能定位源码"
                    } else {
                        "自检失败：没定位到源码"
                    }
                }
            } catch (t: Throwable) {
                ui { toast = "自检失败：" + (t.message ?: "未知错误") }
            }
        }, "panic-selftest").start()
    }

    // ------------------------------------------------------------ gdbstub 断点调试

    private fun snapshotBreakpoints(): List<com.espforge.ide.run.BreakpointSpec> {
        val out = ArrayList<com.espforge.ide.run.BreakpointSpec>()
        synchronized(breakpoints) {
            for ((path, lines) in breakpoints) {
                for (l in lines.sorted()) out.add(com.espforge.ide.run.BreakpointSpec(path, l))
            }
        }
        return out
    }

    private fun buildDebugNotice(sync: com.espforge.ide.run.BreakpointSync?, extra: String?): String {
        val parts = ArrayList<String>()
        if (sync != null) {
            sync.error?.let { parts.add(it) }
            if (sync.unresolved.isNotEmpty()) {
                parts.add("未生效（该行没有可执行代码）：" + sync.unresolved.joinToString("、") { it.short() })
            }
            if (sync.overflow.isNotEmpty()) {
                parts.add("超出硬件断点上限（ESP32/S3 只有 2 个）：" + sync.overflow.joinToString("、") { it.short() })
            }
        }
        if (!extra.isNullOrBlank()) parts.add(extra)
        return parts.joinToString("\n")
    }

    private fun onEditorBreakpoints(path: String, linesJson: String) {
        val lines = HashSet<Int>()
        try {
            val arr = JSONArray(linesJson)
            for (i in 0 until arr.length()) {
                val ln = arr.optInt(i, 0)
                if (ln > 0) lines.add(ln)
            }
        } catch (_: Throwable) {
        }
        val key = path.replace('\\', '/').removePrefix("./")
        if (key.isBlank()) return
        synchronized(breakpoints) {
            if (lines.isEmpty()) breakpoints.remove(key) else breakpoints[key] = lines
        }
        android.util.Log.i("EspForgeDebug", "breakpoints $key -> ${lines.sorted()}")
        if (debugActive && debugPaused && !debugBusy) {
            debugExec.execute { syncBreakpointsWhilePaused() }
        }
    }

    private fun pushBreakpointsFor(relPath: String) {
        val lines = synchronized(breakpoints) { breakpoints[relPath]?.sorted() ?: emptyList() }
        js("CP.setBreakpoints(${JSONArray(lines).toString()})")
    }

    private fun clearAllBreakpoints() {
        synchronized(breakpoints) { breakpoints.clear() }
    }

    private fun syncBreakpointsWhilePaused() {
        val dbg = debugger ?: return
        if (!dbg.attached) return
        val sync = try {
            dbg.syncBreakpoints(snapshotBreakpoints())
        } catch (t: Throwable) {
            ui { if (debugActive && debugPaused) debugNotice = "断点同步失败：${t.message ?: "未知错误"}" }
            return
        }
        ui {
            if (debugActive && debugPaused) {
                debugNotice = buildDebugNotice(sync, null)
                statusLine = "断点已更新：${sync.activeAddrs.size} 个生效"
            }
        }
    }

    private fun applyPauseUi(info: com.espforge.ide.run.PauseInfo, sync: com.espforge.ide.run.BreakpointSync?) {
        debugActive = true
        debugPaused = true
        debugBusy = false
        debugPc = info.pc
        debugFunc = info.func ?: "??"
        debugLine = info.line
        debugVars = info.vars
        debugFileRel = info.relPath
        debugReason = info.reason
        debugPrep = ""
        debugNotice = buildDebugNotice(sync, info.note)
        debugStack = listOf(
            "#0 %s  %s:%d  (0x%08X)".format(
                info.func ?: "??",
                info.relPath?.substringAfterLast('/') ?: "??",
                info.line,
                info.pc,
            )
        )
        statusLine = "调试暂停：${info.func ?: "??"} ${info.relPath?.substringAfterLast('/') ?: "??"}:${info.line}"
        val rel = info.relPath
        if (rel.isNullOrBlank() || info.line <= 0) {
            debugNotice = listOf(debugNotice, "0x%08X 处没有源码信息".format(info.pc))
                .filter { it.isNotBlank() }.joinToString("\n")
            js("CP.clearDebugLine()")
            return
        }
        var file: File? = info.absPath?.let { File(it) }?.takeIf { it.isFile }
        if (file == null) {
            val root = project?.dir
            if (root != null) file = File(root, rel).takeIf { it.isFile }
        }
        if (file == null) {
            debugNotice = listOf(debugNotice, "该位置不在当前工程内：$rel").filter { it.isNotBlank() }.joinToString("\n")
            js("CP.clearDebugLine()")
            return
        }
        val target = file
        val same = active == target
        if (!same) open(target)
        val delay = if (same) 0L else 380L
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (debugActive && debugPaused && active == target) {
                js("CP.setDebugLine(${info.line},true)")
            }
        }, delay)
    }

    /** 在调试工作线程上执行一次「恢复/单步」动作，并在停下后刷新界面 */
    private fun runDebugAction(action: (com.espforge.ide.run.EspDebugger) -> com.espforge.ide.run.PauseInfo?) {
        debugExec.execute {
            val dbg = debugger
            if (dbg == null || !dbg.attached) {
                finishAfterDetach("调试已结束")
                return@execute
            }
            try {
                val info = action(dbg)
                if (info == null || debugDetachReq.get()) {
                    try {
                        dbg.detach()
                    } catch (_: Throwable) {
                    }
                    finishAfterDetach("已停止调试")
                } else {
                    val sync = try {
                        dbg.syncBreakpoints(snapshotBreakpoints())
                    } catch (_: Throwable) {
                        null
                    }
                    ui {
                        if (debugActive && !debugDetachReq.get()) applyPauseUi(info, sync)
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w("EspForgeRsp", "debug action failed", t)
                try {
                    dbg.detach()
                } catch (_: Throwable) {
                }
                debugger = null
                val msg = t.message ?: "未知错误"
                if (debugDetachReq.get()) {
                    finishAfterDetach("已停止调试")
                } else {
                    ui {
                        debugActive = false
                        debugPaused = false
                        debugBusy = false
                        debugReason = "调试已中断"
                        debugNotice = msg
                        debugLine = 0
                        debugVars = emptyList()
                        js("CP.clearDebugLine()")
                        statusLine = "调试已中断"
                        if (serialOpen) startSerialReader()
                    }
                }
            }
        }
    }

    private fun finishAfterDetach(reason: String) {
        debugger = null
        debugDetachReq.set(false)
        ui {
            if (debugActive) {
                debugActive = false
                debugPaused = false
                debugBusy = false
                debugLine = 0
                debugVars = emptyList()
                debugStack = emptyList()
                debugFunc = ""
                debugFileRel = null
                debugPc = 0L
                debugReason = reason
                debugPrep = ""
                js("CP.clearDebugLine()")
                statusLine = reason
            }
            if (serialOpen) startSerialReader()
        }
    }

    private fun detachOnWorker(reason: String) {
        try {
            debugger?.detach()
        } catch (_: Throwable) {
        }
        finishAfterDetach(reason)
    }

    fun startDebug() {
        if (debugActive) {
            toast = "调试已经在跑"
            return
        }
        val p = project ?: run {
            toast = "先打开一个工程"
            return
        }
        if (!serialOpen || conn == null) {
            toast = "正在自动连接 USB 串口…"
            connectSerial(onDone = { ok ->
                if (ok) startDebug() else toast = "没有检测到 USB 串口"
            })
            return
        }
        val elfFile = com.espforge.ide.run.PanicDecoder.findElf(p.dir) ?: run {
            toast = "找不到 build/*.elf，先点构建再调试"
            return
        }
        val targetChip = projectTarget(p.dir)?.takeIf { it == "esp32" || it == "esp32s3" } ?: chip
        debugDetachReq.set(false)
        bottomTab = DEBUG_TAB
        showTerminal = true
        terminalHeight = maxOf(terminalHeight, 320)
        debugActive = true
        debugPaused = false
        debugBusy = true
        debugReason = "正在准备调试…"
        debugPrep = "正在准备调试…"
        debugNotice = ""
        clearPanic()
        debugLine = 0
        debugVars = emptyList()
        debugStack = emptyList()
        debugFunc = ""
        debugFileRel = null
        debugPc = 0L
        js("CP.clearDebugLine()")
        // 串口读线程会抢走 gdbstub 的包：调试期间由 RSP 客户端独占串口
        stopSerialReader()
        val c = conn ?: return
        try {
            c.drain()
        } catch (_: Throwable) {
        }
        val elfInfo = com.espforge.ide.run.ElfDebugInfo(targetChip, elfFile, p.dir)
        debugExec.execute {
            try {
                ui { if (debugActive) debugPrep = "加载调试信息…" }
                elfInfo.prepare { msg -> ui { if (debugActive) debugPrep = msg } }
                ui { if (debugActive) debugPrep = "等待板子响应（Ctrl+C）…" }
                val dbg = com.espforge.ide.run.EspDebugger(
                    io = com.espforge.ide.run.SerialRspIo(c),
                    elf = elfInfo,
                    listener = object : com.espforge.ide.run.DebugListener {
                        override fun onTargetOutput(text: String) {
                            android.util.Log.i("EspForgeDebug", text)
                        }
                    },
                    isDetachRequested = { debugDetachReq.get() },
                )
                debugger = dbg
                val ok = dbg.attach()
                if (!ok) {
                    debugger = null
                    if (debugDetachReq.get()) {
                        finishAfterDetach("已停止调试")
                    } else {
                        ui {
                            debugActive = false
                            debugPaused = false
                            debugBusy = false
                            debugReason = "板子没有响应 gdbstub"
                            debugNotice = "确认三点：\n" +
                                "1) 固件已烧录，且 sdkconfig 打开了 CONFIG_ESP_SYSTEM_GDBSTUB_RUNTIME=y（新建工程默认已开，改完要重新构建烧录）\n" +
                                "2) 调试串口是 UART（CH340/CP210x）或带 gdbstub 补丁的原生 USB 口\n" +
                                "3) 板子此刻在运行用户固件，不是下载模式"
                            statusLine = "调试启动失败"
                            toast = "板子没有响应 gdbstub"
                            if (serialOpen) startSerialReader()
                        }
                    }
                    return@execute
                }
                if (debugDetachReq.get()) {
                    dbg.detach()
                    finishAfterDetach("已停止调试")
                    return@execute
                }
                // 刚 attach 时目标停着：先下发编辑器里的断点，再展示当前位置
                val sync = try {
                    dbg.syncBreakpoints(snapshotBreakpoints())
                } catch (_: Throwable) {
                    null
                }
                val info = dbg.pauseNow()
                ui {
                    if (debugActive && !debugDetachReq.get()) applyPauseUi(info, sync)
                }
            } catch (t: Throwable) {
                try {
                    debugger?.detach()
                } catch (_: Throwable) {
                }
                debugger = null
                val msg = t.message ?: "未知错误"
                if (debugDetachReq.get()) {
                    finishAfterDetach("已停止调试")
                } else {
                    ui {
                        debugActive = false
                        debugPaused = false
                        debugBusy = false
                        debugReason = "调试启动失败"
                        debugNotice = msg
                        statusLine = "调试启动失败"
                        toast = "调试启动失败：$msg"
                        if (serialOpen) startSerialReader()
                    }
                }
            }
        }
    }

    fun debugContinue() {
        if (!(debugActive && debugPaused && !debugBusy)) return
        debugPaused = false
        debugBusy = true
        debugReason = "运行中…"
        debugPrep = "运行中…"
        debugLine = 0
        js("CP.clearDebugLine()")
        runDebugAction { it.continueAndWait() }
    }

    fun debugStepOver() {
        if (!(debugActive && debugPaused && !debugBusy)) return
        debugBusy = true
        debugReason = "单步…"
        runDebugAction { it.stepOverAndWait() }
    }

    fun debugStepInto() {
        if (!(debugActive && debugPaused && !debugBusy)) return
        debugBusy = true
        debugReason = "单步进入…"
        runDebugAction { it.stepIntoAndWait() }
    }

    fun debugStepOut() {
        if (!(debugActive && debugPaused && !debugBusy)) return
        debugBusy = true
        debugReason = "跳出…"
        runDebugAction { it.stepOutAndWait() }
    }

    fun debugStop() {
        if (!debugActive) return
        if (debugDetachReq.get()) return
        debugDetachReq.set(true)
        val wasPaused = debugPaused
        debugBusy = true
        debugReason = "已停止"
        debugPrep = "正在停止…"
        if (!wasPaused) {
            // 运行中/启动中：发 Ctrl+C 打断目标，等待中的工作线程会带着停止包返回并脱离
            debugger?.interrupt()
        } else {
            debugExec.execute { detachOnWorker("已停止调试") }
        }
    }

    fun endDebug(message: String) {
        if (!debugActive && debugger == null) {
            debugReason = message
            return
        }
        debugDetachReq.set(true)
        try {
            debugger?.interrupt()
        } catch (_: Throwable) {
        }
        debugActive = false
        debugPaused = false
        debugBusy = false
        debugLine = 0
        debugVars = emptyList()
        debugStack = emptyList()
        debugFunc = ""
        debugFileRel = null
        debugPc = 0L
        debugReason = message
        debugPrep = ""
        js("CP.clearDebugLine()")
        debugExec.execute {
            try {
                debugger?.detach()
            } catch (_: Throwable) {
            }
            debugger = null
            debugDetachReq.set(false)
            ui { if (serialOpen) startSerialReader() }
        }
    }

    /**
     * 调试信息自检（无串口/无板子也能查问题）：
     *   adb shell am start -n <pkg>/com.espforge.ide.MainActivity --ez dbgself true
     * 日志 tag：EspForgeDebugTest
     */
    fun debugSelfTest() {
        val p = project ?: run { toast = "先打开一个工程"; return }
        val elf = com.espforge.ide.run.PanicDecoder.findElf(p.dir) ?: run {
            toast = "找不到 build/*.elf"; return
        }
        val targetChip = projectTarget(p.dir)?.takeIf { it == "esp32" || it == "esp32s3" } ?: chip
        Thread({
            val tag = "EspForgeDebugTest"
            try {
                val info = com.espforge.ide.run.ElfDebugInfo(targetChip, elf, p.dir)
                info.prepare { msg -> android.util.Log.i(tag, "prepare: $msg") }
                val mainRel = "main/main.c"
                var found: Long? = null
                for (ln in 6..17) {
                    val a = info.addressOfLine(mainRel, ln)
                    android.util.Log.i(tag, "line $ln -> ${a?.let { "0x%08x".format(it) } ?: "null"}")
                    if (ln == 9 || (found == null && a != null && ln == 8)) found = a
                }
                val addr = info.addressOfLine(mainRel, 8) ?: found
                if (addr != null) {
                    val pos = info.symbolize(addr)
                    android.util.Log.i(tag, "symbolize(0x%08x) -> func=%s rel=%s line=%d".format(
                        addr, pos?.func, pos?.relPath, pos?.line ?: 0))
                    val regs = IntArray(35)
                    regs[0] = addr.toInt()
                    regs[2] = 0x3ffc0000.toInt() // a1
                    regs[3] = 5 // a2
                    regs[4] = 7 // a3
                    regs[9] = 12 // a8
                    val stack = byteArrayOf(5, 0, 0, 0, 7, 0, 0, 0)
                    val mem: (Long, Int) -> ByteArray? = { a, len ->
                        val off = (a - 0x3ffc0000L).toInt()
                        if (off < 0 || off + len > stack.size) null else stack.copyOfRange(off, off + len)
                    }
                    val vars = info.variablesAt(addr, regs, mem)
                    android.util.Log.i(tag, "vars -> $vars")
                    val dis = info.disassemble(addr, 16)
                    android.util.Log.i(tag, "disasm -> ${dis.take(4).joinToString(" | ") { "%x %s %s".format(it.addr, it.mnemonic, it.operands) }}")
                    android.util.Log.i(tag, "callRet(0x%08x) -> %s".format(addr, info.callReturnAddress(addr)))
                    ui {
                        bottomTab = DEBUG_TAB
                        showTerminal = true
                        debugActive = false
                        debugReason = "调试信息自检"
                        debugNotice = "line8=${addr?.let { "0x%08x".format(it) } ?: "null"} · ${pos?.func} ${pos?.relPath}:${pos?.line} · vars=$vars"
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.e(tag, "FAIL", t)
                ui { debugNotice = "自检失败：${t.message}" }
            }
        }, "dbg-selftest").start()
    }

    /** Activity 销毁时收尾：尽量脱离 gdbstub，别把硬件断点留在目标上 */
    fun shutdown() {
        try {
            debugDetachReq.set(true)
            debugger?.let { d ->
                try {
                    d.detach()
                } catch (_: Throwable) {
                }
            }
            debugger = null
        } catch (_: Throwable) {
        }
        try {
            debugExec.shutdownNow()
        } catch (_: Throwable) {
        }
        try {
            session.close()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ git

    var gitRepo by mutableStateOf(false)
    var gitBranch by mutableStateOf("")
    var gitStatus by mutableStateOf<List<String>>(emptyList())
    var gitDiff by mutableStateOf("")
    var gitCommitMsg by mutableStateOf("")
    var gitBusy by mutableStateOf(false)
    var gitSelected by mutableStateOf<String?>(null)
    var gitLastCommit by mutableStateOf("")
    var gitTab by mutableStateOf("changes")
    var gitHistory by mutableStateOf<List<String>>(emptyList())
    var gitDiscardPath by mutableStateOf<String?>(null)

    fun gitRefresh() {
        val dir = project?.dir ?: return
        gitBusy = true
        Thread({
            try {
                if (!Toolchain.ensureGit { m -> ui { appendTerminal(m + "\r\n") } }) {
                    ui { toast = "git 不可用"; gitBusy = false }
                    return@Thread
                }
                val repo = com.espforge.ide.run.GitUtil.hasRepo(dir)
                val st = if (repo) com.espforge.ide.run.GitUtil.status(dir) else emptyList()
                val diff = if (repo) com.espforge.ide.run.GitUtil.diff(dir) else ""
                val br = if (repo) com.espforge.ide.run.GitUtil.branch(dir) else ""
                val last = if (repo) com.espforge.ide.run.GitUtil.lastCommit(dir) else ""
                ui {
                    gitRepo = repo
                    gitStatus = st
                    gitDiff = diff
                    gitBranch = br
                    gitLastCommit = last
                    gitSelected = null
                    gitBusy = false
                }
            } catch (t: Throwable) {
                ui {
                    toast = "git 刷新失败: ${t.message}"
                    gitBusy = false
                }
            }
        }, "git-refresh").start()
    }

    fun gitSelectFile(path: String) {
        val dir = project?.dir ?: return
        gitSelected = path
        Thread({
            try {
                val d = com.espforge.ide.run.GitUtil.diffFor(dir, path)
                ui { gitDiff = d }
            } catch (_: Throwable) {
            }
        }, "git-diff").start()
    }

    fun gitStage(path: String) = gitAction("git-add") {
        com.espforge.ide.run.GitUtil.add(it, path)
    }

    fun gitUnstage(path: String) = gitAction("git-unstage") {
        com.espforge.ide.run.GitUtil.unstage(it, path)
    }

    fun gitStageAll() = gitAction("git-add-all") {
        com.espforge.ide.run.GitUtil.addAll(it)
    }

    fun gitDiscard(path: String) {
        val dir = project?.dir ?: return
        Thread({
            try {
                val tracked = com.espforge.ide.run.GitUtil.status(dir).none { it.drop(3).trim() == path && it.startsWith("??") }
                if (tracked) {
                    com.espforge.ide.run.GitUtil.discard(dir, path)
                } else {
                    com.espforge.ide.fs.Workspace.deleteRecursively(File(dir, path))
                }
                ui {
                    gitDiscardPath = null
                    toast = "已丢弃 $path"
                }
                gitRefresh()
            } catch (t: Throwable) {
                ui { toast = "丢弃失败: ${t.message}" }
            }
        }, "git-discard").start()
    }

    fun gitShowHistory() {
        val dir = project?.dir ?: return
        Thread({
            try {
                val lines = com.espforge.ide.run.GitUtil.logLines(dir)
                ui {
                    gitHistory = lines
                    gitTab = "history"
                }
            } catch (t: Throwable) {
                ui { toast = "读取历史失败: ${t.message}" }
            }
        }, "git-log").start()
    }

    private fun gitAction(name: String, op: (File) -> Unit) {
        val dir = project?.dir ?: return
        Thread({
            try {
                op(dir)
                gitRefresh()
            } catch (t: Throwable) {
                ui { toast = "git 操作失败: ${t.message}" }
            }
        }, name).start()
    }

    fun gitInit() {
        val dir = project?.dir ?: return
        Thread({
            try {
                Toolchain.ensureGit { m -> ui { appendTerminal(m + "\r\n") } }
                val out = com.espforge.ide.run.GitUtil.run(dir, listOf("init"))
                ui {
                    appendTerminal(out.replace("\n", "\r\n"))
                    toast = "已初始化 git 仓库"
                }
                gitRefresh()
            } catch (t: Throwable) {
                ui { toast = "git init 失败: ${t.message}" }
            }
        }, "git-init").start()
    }

    fun gitCommit() {
        val dir = project?.dir ?: return
        val msg = gitCommitMsg.trim()
        if (msg.isEmpty()) {
            toast = "先写提交信息"
            return
        }
        Thread({
            try {
                val out = com.espforge.ide.run.GitUtil.run(dir, listOf("commit", "-m", msg))
                ui {
                    appendTerminal(out.replace("\n", "\r\n"))
                    if (out.contains("nothing to commit") || out.contains("no changes added")) {
                        toast = "没有暂存的改动（先点 ＋ 或「全部暂存」）"
                    } else {
                        gitCommitMsg = ""
                        toast = "已提交"
                    }
                }
                gitRefresh()
            } catch (t: Throwable) {
                ui { toast = "提交失败: ${t.message}" }
            }
        }, "git-commit").start()
    }

    // ------------------------------------------------------- 导出 / 导入

    /** 打包当前工程到缓存，然后让用户选保存位置 */
    fun startExport() {
        val p = project ?: return
        Thread({
            try {
                val zip = File(App.ctx.cacheDir, "${p.dir.name}.zip")
                zipDir(p.dir, zip)
                ui {
                    pendingExport = zip
                    activity.launchExport("${p.dir.name}.zip")
                }
            } catch (t: Throwable) {
                ui { toast = "导出失败: ${t.message}" }
            }
        }, "export").start()
    }

    fun finishExport(uri: Uri) {
        val src = pendingExport ?: return
        try {
            App.ctx.contentResolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            }
            toast = "已导出 ${src.name}"
        } catch (t: Throwable) {
            toast = "写出失败: ${t.message}"
        } finally {
            src.delete()
            pendingExport = null
        }
    }

    fun startImport() {
        activity.launchImport()
    }

    fun finishImport(uri: Uri) {
        Thread({
            try {
                val tmp = File(App.ctx.cacheDir, "import.zip")
                App.ctx.contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                val display = queryDisplayName(uri)?.removeSuffix(".zip")
                val tmpDir = File(App.ctx.cacheDir, "import-tmp")
                tmpDir.deleteRecursively()
                tmpDir.mkdirs()
                unzipInto(tmp, tmpDir)
                tmp.delete()
                // 优先用包里的工程名
                val metaName = try {
                    JSONObject(File(tmpDir, ".codepad.json").readText()).optString("name")
                } catch (_: Throwable) {
                    ""
                }
                val name = metaName.ifBlank { display ?: "导入工程" }
                val p = com.espforge.ide.fs.Projects.create(name, com.espforge.ide.fs.Templates.EMPTY)
                tmpDir.copyRecursively(p.dir, overwrite = true)
                tmpDir.deleteRecursively()
                ui {
                    refreshProjects()
                    switchProject(p)
                    toast = "已导入 ${p.name}"
                }
            } catch (t: Throwable) {
                ui { toast = "导入失败: ${t.message}" }
            }
        }, "import").start()
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        App.ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    } catch (_: Throwable) {
        null
    }

    private fun zipDir(dir: File, out: File) {
        java.util.zip.ZipOutputStream(out.outputStream().buffered()).use { zos ->
            val root = dir.toPath()
            dir.walkTopDown().forEach { f ->
                val rel = root.relativize(f.toPath()).toString().replace('\\', '/')
                if (rel.isEmpty()) return@forEach
                if (rel.startsWith("target/") || rel.contains("/target/")) return@forEach
                if (f.isDirectory) {
                    zos.putNextEntry(java.util.zip.ZipEntry("$rel/"))
                    zos.closeEntry()
                } else {
                    zos.putNextEntry(java.util.zip.ZipEntry(rel))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
    }

    private fun unzipInto(zip: File, dir: File) {
        java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                val name = e.name
                if (!name.contains("..") && !name.startsWith("/")) {
                    val target = File(dir, name)
                    if (e.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().use { zis.copyTo(it) }
                    }
                }
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
    }
    // ------------------------------------------------------------ 串口 / 烧录

    var serialPorts by mutableStateOf<List<com.espforge.ide.serial.UsbSerial.PortInfo>>(emptyList())
        private set
    var serialOpen by mutableStateOf(false)
        private set
    var serialLabel by mutableStateOf("")
        private set
    var serialBaud by mutableStateOf(115200)
    var serialInfo by mutableStateOf("未连接")
    var flashing by mutableStateOf(false)
        private set
    var flashInfo by mutableStateOf("未烧录")
        private set
    var flashLog by mutableStateOf("")
        private set
    var flashProgress by mutableStateOf(0)
        private set

    private var conn: com.espforge.ide.serial.SerialConnection? = null
    private var serialThread: Thread? = null
    @Volatile
    private var serialStop = false
    var serialView: WebView? = null
    var serialReady = false
    private val flashBuf = StringBuilder()

    fun appendFlash(line: String) {
        flashBuf.append(line).append('\n')
        if (flashBuf.length > 200_000) flashBuf.delete(0, flashBuf.length - 150_000)
        flashLog = flashBuf.toString()
        // 同时落盘：出问题时可以直接 adb 拉下来看完整协议交互
        try {
            val f = File(App.ctx.filesDir, "logs/flash.log")
            f.parentFile?.mkdirs()
            f.appendText(line + "\n")
        } catch (_: Throwable) {
        }
    }

    /** 清空烧录日志 */
    fun clearFlashLog() {
        flashBuf.setLength(0)
        flashLog = ""
    }

    /** 枚举当前插着的 USB 串口 */
    fun scanPorts() {
        serialPorts = com.espforge.ide.serial.UsbSerial.list(activity)
        statusLine = if (serialPorts.isEmpty()) "没找到 USB 串口" else "找到 ${serialPorts.size} 个串口"
    }

    fun connectSerial(index: Int = 0, onDone: ((Boolean) -> Unit)? = null) {
        if (serialOpen) {
            onDone?.invoke(true)
            return
        }
        val list = com.espforge.ide.serial.UsbSerial.list(activity)
        serialPorts = list
        if (list.isEmpty()) {
            toast = "没有检测到 USB 设备：检查 OTG 线、板子供电、串口芯片型号"
            onDone?.invoke(false)
            return
        }
        val info = list.getOrNull(index) ?: list.first()
        com.espforge.ide.serial.UsbSerial.requestPermission(activity, info.device) { granted ->
            ui {
                if (!granted) {
                    toast = "USB 权限被拒绝"
                    onDone?.invoke(false)
                    return@ui
                }
                val c = com.espforge.ide.serial.SerialConnection(activity, info)
                if (!c.open(serialBaud)) {
                    toast = "打开串口失败（设备可能被别的 App 占用）"
                    onDone?.invoke(false)
                    return@ui
                }
                conn = c
                serialOpen = true
                serialRxBytes = 0
                synchronized(pendingSerial) { pendingSerial.reset() }
                serialLabel = c.name
                serialInfo = c.name + " · " + serialBaud + " bps"
                showTerminal = true
                serialJs("CP.term.clear()")
                startSerialReader()
                statusLine = "串口已连接：" + c.name
                onDone?.invoke(true)
            }
        }
    }

    fun disconnectSerial() {
        if (debugActive) endDebug("串口已断开")
        stopSerialReader()
        try {
            conn?.close()
        } catch (_: Throwable) {
        }
        conn = null
        serialOpen = false
        serialInfo = "未连接"
        statusLine = "串口已断开"
    }

    private fun startSerialReader() {
        val c = conn ?: return
        if (!serialOpen) return
        val old = serialThread
        if (old != null && old.isAlive) return
        serialStop = false
        serialThread = Thread({
            while (!serialStop && c.isOpen) {
                val data = c.read(80)
                if (data.isNotEmpty()) serialWrite(data)
            }
        }, "serial-reader").also { it.start() }
    }

    private fun stopSerialReader() {
        serialStop = true
        try {
            serialThread?.join(600)
        } catch (_: Throwable) {
        }
        serialThread = null
    }

    /** 串口面板里的键盘输入 → 设备 */
    fun serialInput(bytes: ByteArray) {
        conn?.write(bytes)
    }

    fun serialReset() {
        val c = conn ?: return
        toast = "复位芯片"
        if (!debugActive) {
            debugNotice = ""
            clearPanic()
        }
        try {
            c.hardReset()
        } catch (_: Throwable) {
        }
    }

    fun serialToBootloader() {
        val c = conn ?: return
        toast = if (c.isUsbJtag) "进入下载模式（USB-JTAG）" else "进入下载模式"
        Thread({
            try {
                if (c.isUsbJtag) {
                    c.usbJtagReset()
                    // 复位后 USB 会重新枚举，把端口接回来
                    Thread.sleep(300)
                    c.reconnect()
                } else {
                    c.resetIntoBootloader()
                }
            } catch (_: Throwable) {
            }
        }, "serial-bootloader").start()
    }

    fun changeSerialBaud(baud: Int) {
        serialBaud = baud
        if (conn?.setBaud(baud) == true) {
            serialInfo = (conn?.name ?: "") + " · " + baud + " bps"
        }
    }

    fun serialJs(code: String) {
        ui {
            try {
                if (serialReady) serialView?.evaluateJavascript(code, null)
            } catch (_: Throwable) {
            }
        }
    }

    /** 串口收到的字节数（面板上显示，用来确认数据真的在流动） */
    var serialRxBytes by mutableStateOf(0)
        private set

    private val pendingSerial = java.io.ByteArrayOutputStream()

    /**
     * 串口数据 → 面板。WebView 只能在主线程动，而且页面没加载完之前的
     * 数据不能丢（先攒着，ready 后 flush）。
     */
    fun serialWrite(data: ByteArray) {
        if (data.isEmpty()) return
        // 先做逐行嗅探（崩溃分析），再显示
        try {
            val text = String(data, Charsets.UTF_8)
            synchronized(serialLineBuf) {
                serialLineBuf.append(text)
                while (true) {
                    val idx = serialLineBuf.indexOf("\n")
                    if (idx < 0) break
                    val line = serialLineBuf.substring(0, idx).trimEnd('\r')
                    serialLineBuf.delete(0, idx + 1)
                    if (line.isNotEmpty()) scanPanicLine(line)
                }
                if (serialLineBuf.length > 8192) {
                    serialLineBuf.setLength(0)
                }
            }
        } catch (_: Throwable) {
        }
        ui {
            serialRxBytes += data.size
            if (!serialReady) {
                synchronized(pendingSerial) { pendingSerial.write(data) }
                return@ui
            }
            val b64 = Base64.encodeToString(data, Base64.NO_WRAP)
            try {
                serialView?.evaluateJavascript("CP.term.write('$b64')", null)
            } catch (_: Throwable) {
            }
        }
    }

    /** 串口面板 ready 后把攒下的数据补上 */
    fun flushPendingSerial() {
        val pending = synchronized(pendingSerial) {
            val b = pendingSerial.toByteArray()
            pendingSerial.reset()
            b
        }
        if (pending.isEmpty()) return
        val b64 = Base64.encodeToString(pending, Base64.NO_WRAP)
        try {
            serialView?.evaluateJavascript("CP.term.write('$b64')", null)
        } catch (_: Throwable) {
        }
    }

    /**
     * 烧录：读 build/flasher_args.json，按里面的偏移写进 flash。
     * 等价于 `idf.py -p <port> flash`，只是串口走 UsbManager。
     */
    /**
     * 调试用：探测板子（芯片型号、安全状态、关键寄存器），不烧录。
     */
    fun probe() {
        bottomTab = DEBUG_TAB
        showTerminal = true
        flashBuf.setLength(0)
        flashLog = ""
        try {
            val f = File(App.ctx.filesDir, "logs/flash.log")
            f.parentFile?.mkdirs()
            f.writeText("")
        } catch (_: Throwable) {
        }
        flashInfo = "探测板子…"
        // 探测期间必须停掉串口读线程，否则它会把 ROM 的回包抢走
        stopSerialReader()
        val wasOpen = serialOpen
        Thread({
            try {
                if (!serialOpen) {
                    ui { connectSerial() }
                    var i = 0
                    while (!serialOpen && i < 50) {
                        Thread.sleep(100)
                        i++
                    }
                }
                val c = conn ?: throw IllegalStateException("USB 串口没连上")
                val f = com.espforge.ide.serial.EspFlasher(c, chip) { line -> ui { appendFlash(line) } }
                val info = f.probeChip()
                ui {
                    boardInfo = info
                    flashInfo = if (info.isEmpty()) "探测失败" else "探测完成"
                }
            } catch (t: Throwable) {
                ui {
                    appendFlash("! " + (t.message ?: "未知错误"))
                    flashInfo = "探测失败"
                }
            } finally {
                ui { if ((wasOpen || serialOpen) && serialOpen) startSerialReader() }
            }
        }, "probe").start()
    }

    /** 调试用：USB-JTAG 传输自检（读 IDCODE），为源码级调试打地基 */
    fun jtagTest() {
        bottomTab = DEBUG_TAB
        showTerminal = true
        flashBuf.setLength(0)
        flashLog = ""
        appendFlash("=== USB-JTAG 传输自检 ===")
        stopSerialReader()
        Thread({
            try {
                val list = com.espforge.ide.serial.UsbSerial.list(activity)
                appendFlash("USB 设备数：${list.size}")
                val info = list.firstOrNull() ?: throw IllegalStateException("没有检测到 USB 设备")
                appendFlash("设备：${info.label()}")
                val latch = java.util.concurrent.CountDownLatch(1)
                var granted = false
                com.espforge.ide.serial.UsbSerial.requestPermission(activity, info.device) { ok ->
                    granted = ok
                    latch.countDown()
                }
                latch.await(12, java.util.concurrent.TimeUnit.SECONDS)
                appendFlash("USB 权限：$granted")
                if (!granted) throw IllegalStateException("没有 USB 权限")

                for (div in intArrayOf(1, 4, 16, 64)) {
                    val j = com.espforge.ide.serial.JtagUsb(activity, info.device)
                    if (!j.open(div)) {
                        appendFlash("打开 JTAG 接口失败（div=$div）")
                        j.close()
                        continue
                    }
                    val id = j.readIdcode()
                    appendFlash("命令流 div=%-3d → IDCODE = 0x%08X".format(div, id))
                    val bb = j.readIdcodeBitbang()
                    appendFlash(
                        "逐线   div=%-3d → IDCODE = %s".format(
                            div,
                            if (bb == null) "读 TDO 失败" else "0x%08X".format(bb),
                        )
                    )
                    j.close()
                    if (bb != null && bb != 0L && bb != 0xFFFFFFFFL) {
                        appendFlash("JTAG TAP 已通（逐线方式拿到 IDCODE）")
                        break
                    }
                }
            } catch (t: Throwable) {
                appendFlash("! " + (t.message ?: "未知错误"))
            } finally {
                ui { if (serialOpen) startSerialReader() }
            }
        }, "jtag-test").start()
    }

    /** 调试用：把 USB-JTAG 暴露成 OpenOCD 的 remote_bitbang 适配器 */
    private var bitbang: com.espforge.ide.serial.RemoteBitbang? = null

    fun startBitbang() {
        bottomTab = DEBUG_TAB
        showTerminal = true
        flashBuf.setLength(0)
        flashLog = ""
        stopSerialReader()
        Thread({
            try {
                val info = com.espforge.ide.serial.UsbSerial.list(activity).firstOrNull()
                    ?: throw IllegalStateException("没有检测到 USB 设备")
                val latch = java.util.concurrent.CountDownLatch(1)
                var granted = false
                com.espforge.ide.serial.UsbSerial.requestPermission(activity, info.device) { ok ->
                    granted = ok
                    latch.countDown()
                }
                latch.await(12, java.util.concurrent.TimeUnit.SECONDS)
                if (!granted) throw IllegalStateException("没有 USB 权限")
                val bb = com.espforge.ide.serial.RemoteBitbang(activity, info.device, 5557) { line ->
                    ui { appendFlash(line) }
                }
                if (!bb.start()) throw IllegalStateException("启动 remote_bitbang 失败")
                bitbang = bb
                appendFlash("remote_bitbang 已监听 5557（OpenOCD: adapter driver remote_bitbang）")
            } catch (t: Throwable) {
                appendFlash("! " + (t.message ?: "未知错误"))
            }
        }, "bitbang-start").start()
    }

    fun flash() {
        if (flashing) return
        val p = project ?: run {
            toast = "先新建一个工程"
            return
        }
        if (!serialOpen) {
            toast = "正在自动检测 USB 串口…"
            connectSerial(onDone = { ok ->
                if (ok) flash() else toast = "没有检测到 USB 串口，烧录取消"
            })
            return
        }
        val c = conn ?: return
        val probe = com.espforge.ide.serial.EspFlasher(c, chip)
        val images: List<com.espforge.ide.serial.EspFlasher.Image>
        try {
            images = probe.parseFlasherArgs(p.dir).first
        } catch (t: Throwable) {
            toast = t.message ?: "读取烧录参数失败"
            bottomTab = BUILD_TAB
            return
        }
        if (images.isEmpty()) {
            toast = "没有可烧录的固件"
            return
        }
        // 以固件实际的构建目标为准：idf.py 把 chip 写在 flasher_args.json 里，
        // 不能依赖界面上选的芯片（App 重启后会回到默认 esp32，命令格式就错了）
        val targetChip = probe.parseChip(p.dir) ?: chip
        flashing = true
        flashProgress = 0
        flashInfo = "烧录中…"
        flashBuf.setLength(0)
        flashLog = ""
        try {
            val f = File(App.ctx.filesDir, "logs/flash.log")
            f.parentFile?.mkdirs()
            f.writeText("")
        } catch (_: Throwable) {
        }
        bottomTab = FLASH_TAB
        showTerminal = true
        if (!debugActive) {
            debugNotice = ""
            clearPanic()
        }
        stopSerialReader()
        val wasOpen = serialOpen
        Thread({
            val flasher = com.espforge.ide.serial.EspFlasher(c, targetChip) { line -> ui { appendFlash(line) } }
            ui { appendFlash("目标芯片：$targetChip") }
            try {
                flasher.flashAll(images, baud = serialBaud, fastBaud = 460800) { name, done, total ->
                    ui {
                        flashInfo = "烧录 $name  $done / $total"
                        flashProgress = if (total > 0) done * 100 / total else 0
                    }
                }
                ui {
                    flashing = false
                    flashProgress = 100
                    flashInfo = "烧录完成，已复位"
                    statusLine = "烧录完成"
                    toast = "烧录完成"
                }
                // 烧完留在烧录日志页；启动日志在调试页的串口控制台里看
            } catch (t: Throwable) {
                ui {
                    flashing = false
                    flashInfo = "烧录失败"
                    statusLine = "烧录失败"
                    appendFlash("! " + (t.message ?: "未知错误"))
                    toast = "烧录失败：" + (t.message ?: "")
                }
            } finally {
                ui { if (wasOpen && serialOpen) startSerialReader() }
            }
        }, "esp-flash").start()
    }

    fun ensureTerminal() {
        android.util.Log.i("EspForge", "ensureTerminal enter")
        android.util.Log.i("EspForge", "ensureTerminal: initialized=" + ::session.isInitialized + " running=" + (if (::session.isInitialized) session.running else false))
        if (::session.isInitialized && session.running) return
        session = newSession()
        loadSettings()
        if (terminalReady) startSession()
    }

    private fun newSession(): TerminalSession = TerminalSession(
        onOutput = { bytes -> appendTerminalBytes(bytes) },
        onExit = { code ->
            ui {
                appendTerminal("\r\n\u001b[38;5;244m[shell exited: $code]\u001b[0m\r\n")
            }
        }
    )

    /** 生成终端初始化脚本：彩色提示符、别名、欢迎横幅 */
    private fun shellInitFile(): File {
        val dir = File(App.ctx.filesDir, "terminal")
        dir.mkdirs()
        val f = File(dir, "init.sh")
        // 剥离前缀必须按当前包名动态生成（debug 包带 .dev 后缀，写死 com.espforge.ide 永远匹配不上），
        // 路径只显示到工程名：files/projects/blink[/子目录] → ~/blink[/子目录]
        val filesA = App.ctx.filesDir.absolutePath
        val filesB = "/data/data/${App.ctx.packageName}/files"
        val script = """
            |# CodePad shell init (auto-generated)
            |__esc=${'$'}(printf '\033')
            |
            |__cp_path() {
            |  __p="${'$'}PWD"
            |  case "${'$'}__p" in
            |    $filesA*) __p="${'$'}{__p#$filesA}" ;;
            |    $filesB*) __p="${'$'}{__p#$filesB}" ;;
            |  esac
            |  case "${'$'}__p" in
            |    /projects/*) __p="${'$'}{__p#/projects}" ;;
            |  esac
            |  case "${'$'}__p" in
            |    "") printf '~' ;;
            |    *) printf '~%s' "${'$'}__p" ;;
            |  esac
            |}
            |
            |__cp_git() {
            |  [ -f .git/HEAD ] || return
            |  __h=${'$'}(cat .git/HEAD 2>/dev/null)
            |  case "${'$'}__h" in
            |    ref:*) printf ' %s' "${'$'}{__h#ref: refs/heads/}" ;;
            |    *) printf ' %s' "${'$'}(printf '%s' "${'$'}__h" | cut -c1-7)" ;;
            |  esac
            |}
            |
            |PS1="${'$'}{__esc}[38;5;41m❯${'$'}{__esc}[0m ${'$'}{__esc}[38;5;250m\${'$'}(__cp_path)${'$'}{__esc}[0m${'$'}{__esc}[38;5;36m\${'$'}(__cp_git)${'$'}{__esc}[0m "
            |
            |alias ls='ls --color=auto'
            |alias ll='ls -l'
            |alias la='ls -la'
            |alias cls='clear'
            |alias ..='cd ..'
            |alias ...='cd ../..'
            |
        """.trimMargin()
        f.writeText(script)
        return f
    }
    private fun startSession() {
        android.util.Log.i("EspForge", "startSession: cwd=" + (project?.dir?.absolutePath ?: "?"))
        startSessionIn(project?.dir ?: App.ctx.filesDir)
    }

    fun onTerminalReady() {
        android.util.Log.i("EspForge", "onTerminalReady: enter")
        // 这个回调来自 WebView 的 JavaBridge 线程。evaluateJavascript 只能在主线程调用，
        // 之前在这里直接调 applyTerminalSettings() 会抛 "WebView method called on wrong
        // thread"，整段中断 —— PTY 永远没启动，终端黑屏。所有 WebView 交互都放主线程。
        ui {
            terminalReady = true
            android.util.Log.i("EspForge", "onTerminalReady: on ui thread, starting pty")
            try {
                applyTerminalSettings()
            } catch (t: Throwable) {
                android.util.Log.w("EspForge", "applyTerminalSettings failed: " + t.message)
            }
            val pending = pendingTerminal.toByteArray()
            pendingTerminal.reset()
            if (pending.isNotEmpty()) {
                termJs("CP.term.write('" + Base64.encodeToString(pending, Base64.NO_WRAP) + "')")
            }
            ensureTerminal()
        }
    }

    fun appendTerminal(text: String) {
        android.util.Log.i("EspForge", "appendTerminal len=" + text.length)
        appendTerminalBytes(text.toByteArray(Charsets.UTF_8))
    }

    private fun appendTerminalBytes(bytes: ByteArray) {
        ui {
            if (!terminalReady) {
                pendingTerminal.write(bytes)
                return@ui
            }
            termJs("CP.term.write('" + Base64.encodeToString(bytes, Base64.NO_WRAP) + "')")
        }
    }

    fun terminalInput(bytes: ByteArray) {
        session.write(bytes)
    }

    fun terminalResize(cols: Int, rows: Int) {
        if (cols < 10 || rows < 2) return
        if (::session.isInitialized && session.running) session.resizeCols(cols, rows)
    }

    fun clearTerminal() = termJs("CP.term.clear()")

    fun restartTerminal(cwd: java.io.File? = null) {
        try {
            session.close()
        } catch (_: Throwable) {
        }
        session = newSession()
        clearTerminal()
        if (terminalReady) {
            terminalWorkingDir = cwd
            startSessionIn(cwd)
        }
    }

    private var terminalWorkingDir: File? = null

    private fun startSessionIn(cwd: File?) {
        val dir = cwd ?: terminalWorkingDir ?: project?.dir ?: App.ctx.filesDir
        terminalWorkingDir = dir
        val env = arrayOf(
            "HOME=" + dir.absolutePath,
            "PATH=" + (Toolchain.env()["PATH"] ?: "/system/bin:/system/xbin"),
            "CARGO_HOME=" + java.io.File(App.ctx.filesDir, "cargo-home").apply { mkdirs() }.absolutePath,
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "TMPDIR=" + App.ctx.cacheDir.absolutePath,
            "ENV=" + shellInitFile().absolutePath,
            "CODEPAD_PROJECT=" + (project?.name ?: "CodePad"),
        )
        if (!session.start(dir.absolutePath, 24, 80, env)) {
            android.util.Log.i("EspForge", "startSessionIn: failed cwd=" + dir.absolutePath)
            appendTerminal(
                "\u001b[31mPTY 启动失败\u001b[0m（libptybridge.so 没加载：\u001b[38;5;244m" +
                    (if (com.espforge.ide.term.Pty.loaded) "库已加载，forkpty/exec 失败" else "找不到 libptybridge.so") +
                    "\u001b[0m）\r\n"
            )
        }
    }

    // --------------------------------------------------------------- 编辑器

    // ---------------------------------------------------------------- 设置

    private val settingsPrefs
        get() = App.ctx.getSharedPreferences("codepad-settings", android.content.Context.MODE_PRIVATE)

    var editorFontSize by mutableStateOf(13)
    var editorTabSize by mutableStateOf(4)
    var editorWordWrap by mutableStateOf(false)
    var terminalFontSize by mutableStateOf(12.5f)
    var settingsOpen by mutableStateOf(false)

    /** 从 PackageManager 读真实版本号，避免硬编码落后 */
    val appVersion: String by lazy {
        try {
            val pi = App.ctx.packageManager.getPackageInfo(App.ctx.packageName, 0)
            pi.versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }
    }

    private fun loadSettings() {
        val sp = settingsPrefs
        editorFontSize = sp.getInt("editorFont", 13)
        editorTabSize = sp.getInt("tabSize", 4)
        editorWordWrap = sp.getBoolean("wordWrap", false)
        terminalFontSize = sp.getFloat("terminalFont", 12.5f)
        chip = sp.getString("chip", "esp32") ?: "esp32"
    }

    fun applyEditorSettings() {
        js(
            "CP.applySettings({fontSize:" + editorFontSize +
                ",tabSize:" + editorTabSize +
                ",wordWrap:" + editorWordWrap + "})"
        )
    }

    fun applyTerminalSettings() {
        termJs("CP.setFontSize(" + terminalFontSize + ")")
    }

    fun changeEditorFontSize(v: Int) {
        editorFontSize = v.coerceIn(9, 28)
        settingsPrefs.edit().putInt("editorFont", editorFontSize).apply()
        applyEditorSettings()
    }

    fun changeTabSize(v: Int) {
        editorTabSize = v.coerceIn(1, 8)
        settingsPrefs.edit().putInt("tabSize", editorTabSize).apply()
        applyEditorSettings()
    }

    fun changeWordWrap(v: Boolean) {
        editorWordWrap = v
        settingsPrefs.edit().putBoolean("wordWrap", v).apply()
        applyEditorSettings()
    }

    fun changeTerminalFontSize(v: Float) {
        terminalFontSize = v.coerceIn(9f, 26f)
        settingsPrefs.edit().putFloat("terminalFont", terminalFontSize).apply()
        applyTerminalSettings()
    }

    // ------------------------------------------------------------ 全局搜索

    var searchOpen by mutableStateOf(false)
    var searchQuery by mutableStateOf("")
    var searchCase by mutableStateOf(false)
    var searchBusy by mutableStateOf(false)
    var searchResults by mutableStateOf<List<com.espforge.ide.fs.SearchService.Hit>>(emptyList())
    var searchSummary by mutableStateOf("")

    fun toggleSearch() {
        searchOpen = !searchOpen
        if (searchOpen) showSidebar = true
    }

    fun runSearch() {
        val root = project?.dir ?: return
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            searchResults = emptyList()
            searchSummary = ""
            return
        }
        searchBusy = true
        Thread({
            val hits = try {
                com.espforge.ide.fs.SearchService.search(root, q, searchCase)
            } catch (t: Throwable) {
                emptyList()
            }
            ui {
                searchResults = hits
                searchSummary = when {
                    hits.isEmpty() -> "没有匹配"
                    hits.size >= 300 -> "300+ 处（已截断）"
                    else -> "${hits.size} 处匹配"
                }
                searchBusy = false
            }
        }, "search").start()
    }

    fun openHit(h: com.espforge.ide.fs.SearchService.Hit) {
        val f = File(h.path)
        if (!f.isFile) {
            toast = "文件不存在了"
            return
        }
        open(f)
        val line = h.line
        val col = h.col
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            js("CP.gotoLine($line,$col)")
        }, 220)
    }

    fun showIme() {
        try {
            val imm = activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            editorView?.let { imm.showSoftInput(it, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }
        } catch (_: Throwable) {
        }
    }

    fun js(code: String) {
        editorView?.evaluateJavascript(code, null)
    }

    fun termJs(code: String) {
        ui {
            try {
                terminalView?.evaluateJavascript(code, null)
            } catch (_: Throwable) {
            }
        }
    }

    fun ui(block: () -> Unit) {
        activity.runOnUiThread {
            try {
                block()
            } catch (_: Throwable) {
            }
        }
    }

    // --------------------------------------------------------------- 命令

    private fun handleCommand(id: String) {
        when (id) {
            "save" -> js("CP.requestSave()")
            "toggleBreakpoint" -> js("CP.toggleBreakpointAtCursor()")
            "run" -> js("CP.requestRun()")
            "newProject" -> openDialog("newProject")
            "newFile" -> openDialog("newFile", project?.dir)
            "newFolder" -> openDialog("newFolder", project?.dir)
            "rename" -> active?.let { openDialog("renameNode", it) }
            "delete" -> active?.let { openDialog("deleteNode", it) }
            "renameProject" -> openDialog("renameProject")
            "deleteProject" -> openDialog("deleteProject")
            "toggleTerminal" -> showTerminal = !showTerminal
            "toggleSidebar" -> showSidebar = !showSidebar
            "reloadExtensions" -> reloadExtensions()
            "about" -> openDialog("about")
        }
    }

    fun openDialog(name: String, target: File? = null) {
        dialogTarget = target
        dialog = name
    }

    fun reloadExtensions() {
        Languages.reload()
        refreshTree()
        toast = "扩展已重新加载"
    }

    fun closeDialog() {
        dialog = null
        dialogTarget = null
    }

    fun handleBack(): Boolean {
        if (dialog != null) {
            closeDialog()
            return true
        }
        if (showTerminal) {
            showTerminal = false
            return true
        }
        return false
    }

    // 放到最后：确保所有 Compose 状态属性都已初始化，避免 init 里访问到 null 委托
    init {
        loadSettings()
        session = newSession()
        val p = Projects.bootstrap()
        switchProject(p, persist = false)
        refreshPack()
    }
}