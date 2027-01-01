package dev.hiddenbox

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.util.Random

/** Synthetic inputs only. Shared storage requires the explicit saf flag and a user-selected test directory. */
@UnstableApi
class PlaybackProbe : Instrumentation() {
    private var safFolder: String? = null
    private var collection = false
    private var deletion = false
    private var deletionModel = false
    private var pickerOnly = false
    private var launcherProbe: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        pickerOnly = arguments?.getString("picker") == "true"
        collection = arguments?.getString("collection") == "true"
        deletionModel = arguments?.getString("deletion") == "model"
        deletion = deletionModel || arguments?.getString("deletion") == "true"
        safFolder = arguments?.getString("saf")
        launcherProbe = arguments?.getString("launcher")
        start()
    }

    private fun report(message: String) {
        sendStatus(1, Bundle().apply { putString("stream", "\n$message\n") })
    }

    private fun <T> onUi(block: () -> T): T {
        var result: Result<T>? = null
        runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun waitUntil(name: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15000
        while (!onUi(condition)) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timeout: $name" }
            SystemClock.sleep(40)
        }
    }

    // Exercise the real AndroidX contracts and result callbacks without reading
    // the user's media or requesting a real folder grant.
    private fun checkPickers(activity: MainActivity) {
        val launches = java.util.concurrent.CopyOnWriteArrayList<Intent>()
        val permissionFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        val testFolder = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FTesting")
        val replacement = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FSecond")
        val original = activity.saveFolders
        val grants = object : SaveFolders {
            @Volatile var folder: SaveFolder? = null
            @Volatile var unavailable = false
            override fun previous(): SaveFolder? {
                if (unavailable) throw FolderUnavailable()
                return folder
            }
            override fun select(tree: Uri, grantedFlags: Int): SaveFolder {
                check(grantedFlags and permissionFlags == permissionFlags)
                return SaveFolder(tree, "Testing", true).also { folder = it }
            }
        }
        onUi { activity.saveFolders = grants }
        var nextTree: Uri? = null
        val monitor = object : ActivityMonitor() {
            override fun onStartActivity(intent: Intent): ActivityResult {
                launches.add(intent)
                return if (intent.action == Intent.ACTION_OPEN_DOCUMENT_TREE) {
                    check(intent.flags and permissionFlags == permissionFlags)
                    if (nextTree == null) ActivityResult(Activity.RESULT_CANCELED, null)
                    else ActivityResult(Activity.RESULT_OK, Intent().setData(nextTree).addFlags(permissionFlags))
                } else {
                    ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.parse("content://probe/test.mp4")))
                }
            }
        }
        addMonitor(monitor)
        try {
            onUi { activity.chooseGalleryVideo() }
            waitUntil("gallery result") { activity.page is Page.Destination }
            waitForIdleSync()
            val video = launches.single()
            check(video.type == "video/*" && video.action != Intent.ACTION_OPEN_DOCUMENT_TREE)
            if (Build.VERSION.SDK_INT >= 33) check(video.action == android.provider.MediaStore.ACTION_PICK_IMAGES)
            report("Gallery: ${video.action}, ${video.type}, no automatic folder prompt")
            onUi { activity.chooseTree(true) }
            waitForIdleSync()
            check(launches.size == 2 && launches.last().action == Intent.ACTION_OPEN_DOCUMENT_TREE)
            check(launches.last().hasExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI))
            waitUntil("cancel destination") { activity.page is Page.Destination }
            onUi { activity.home(); activity.chooseVideoFile() }
            waitUntil("file result") { activity.page is Page.Destination }
            check(launches.size == 3 && launches.last().action == Intent.ACTION_OPEN_DOCUMENT)
            check(launches.last().type == "video/*")
            report("Folder cancellation preserved selection. Files fallback: video/*")

            nextTree = testFolder
            onUi { activity.chooseTree(true) }
            waitUntil("first destination") { (activity.page as? Page.Password)?.destination?.tree == testFolder }
            val before = launches.size
            onUi { activity.home(); activity.chooseGalleryVideo() }
            waitUntil("reuse folder") { (activity.page as? Page.Password)?.destination?.tree == testFolder }
            check(launches.size == before + 1 && launches.last().type == "video/*")
            nextTree = null
            onUi { activity.chooseTree(true) }
            waitForIdleSync()
            check(onUi { (activity.page as? Page.Password)?.destination?.tree == testFolder })
            nextTree = replacement
            onUi { activity.chooseTree(true) }
            waitUntil("replace folder") { (activity.page as? Page.Password)?.destination?.tree == replacement }
            onUi { activity.home(); activity.chooseVideoFile() }
            waitUntil("reuse replacement") { (activity.page as? Page.Password)?.destination?.tree == replacement }
            report("Reused folder on second video. Cancel and replacement passed.")
            grants.unavailable = true
            onUi { activity.home(); activity.chooseGalleryVideo() }
            waitUntil("unavailable folder") { (activity.page as? Page.Destination)?.error != null }
            report("Unavailable folder returns to destination selection")
        } finally {
            removeMonitor(monitor)
            onUi { activity.home(); activity.saveFolders = original }
        }
    }

    @Suppress("DEPRECATION")
    private fun checkLauncher(mode: String) {
        val app = targetContext
        val pkg = app.packageName
        check(pkg == "dev.hiddenbox.prototype.launcherprobe") { "Use -PlauncherProbe=true for this test" }
        val pm = app.packageManager
        val launcher = Launcher(app)
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        fun verify(style: LauncherStyle) {
            val info = pm.queryIntentActivities(intent, 0).single().activityInfo
            check(info.name == style.alias && info.targetActivity == VaultActivity::class.java.name)
            check(info.exported && info.loadLabel(pm).toString() == app.getString(style.title))
            check(info.iconResource == style.icon)
            check(info.loadIcon(pm).intrinsicWidth > 0)
            check(pm.getLaunchIntentForPackage(pkg)?.component?.className == style.alias)
            check(Launcher(app).current() == style)
            val entries = app.getSystemService(android.content.pm.LauncherApps::class.java)
                .getActivityList(pkg, android.os.Process.myUserHandle())
            check(entries.single().componentName.className == style.alias)
            check(entries.single().label.toString() == app.getString(style.title))
            report("One launcher entry, label and icon OK: " + style.name)
        }
        when (mode) {
            "switch" -> {
                verify(LauncherStyle.BOX)
                for (style in LauncherStyle.entries.drop(1)) {
                    check(launcher.select(style))
                    verify(style)
                }
            }
            "restore" -> {
                verify(LauncherStyle.TOOLS)
                check(launcher.select(LauncherStyle.BOX))
                verify(LauncherStyle.BOX)
                renderLauncherIcons()
            }
            else -> error("Unknown launcher probe")
        }
    }

    // Draw only resources from the isolated test APK, without capturing the screen.
    private fun renderLauncherIcons() {
        val bitmap = android.graphics.Bitmap.createBitmap(1100, 216, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(0xff0b1016.toInt())
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 26f
            textAlign = android.graphics.Paint.Align.CENTER
            color = 0xffeff6fb.toInt()
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        LauncherStyle.entries.forEachIndexed { i, style ->
            val center = i * 216 + 118
            val icon = checkNotNull(targetContext.getDrawable(style.icon))
            icon.setBounds(center - 57, 28, center + 57, 142)
            icon.draw(canvas)
            canvas.drawText(targetContext.getString(style.title), center.toFloat(), 182f, paint)
        }
        File(targetContext.cacheDir, "launcher-preview.png").outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    override fun onStart() {
        val root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "hb-probe-").toFile()
        val result = runCatching {
            launcherProbe?.let {
                if (it in setOf("settings", "calculator", "reenter")) checkCollection(root, settingsOnly = true)
                else checkLauncher(it)
                return@runCatching
            }
            if (collection || deletion) {
                if (deletion) check(safFolder == null)
                checkCollection(root)
                return@runCatching
            }
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            waitUntil("window") { activity.hasWindowFocus() }
            onUi {
                check(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            if (pickerOnly) {
                checkPickers(activity)
                return@runCatching
            }
            val video = File(root, "generated.mp4")
            generate(video)
            val bytes = video.length()
            report("Synthetic AVC MP4: $bytes bytes")
            val store = object : PartStore {
                override fun create(name: String) = File(root, name).outputStream()
                override fun open(name: String) = Files.newByteChannel(File(root, name).toPath())
            }
            val password = "я".toByteArray()
            val start = SystemClock.elapsedRealtime()
            video.inputStream().use {
                activity.box.importVideo(store, it, password, 16 * MIB).close()
            }
            check(video.delete())
            val count = root.listFiles()!!.count { it.name.startsWith("p") }
            report("Argon2id, encryption & full readback: ${SystemClock.elapsedRealtime() - start} ms, $count parts, original removed")
            check(count >= 2)
            try {
                activity.box.unlock(store, "incorrect password".toByteArray()).close()
                error("Unexpected access")
            } catch (_: GeneralSecurityException) {
                report("Wrong password rejected")
            }

            activity.box.unlock(store, password).use { session ->
                val begin = SystemClock.elapsedRealtime()
                val player = onUi {
                    activity.showVideo("HB-TEST", session)
                    (activity.page as Page.Viewing).player
                }
                waitUntil("first rendered frame") {
                    check(player.playerError == null) { player.playerError.toString() }
                    player.isPlaying && (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
                }
                report("First frame within ${SystemClock.elapsedRealtime() - begin} ms")
                onUi {
                    check(player.isCurrentMediaItemSeekable)
                    player.pause()
                    check(!player.playWhenReady)
                }
                for (percent in listOf(90, 10, 50)) {
                    val pos = onUi { player.duration * percent / 100 }
                    val frames = onUi { player.videoDecoderCounters!!.renderedOutputBufferCount }
                    val seekTime = SystemClock.elapsedRealtime()
                    onUi { player.seekTo(pos); player.play() }
                    waitUntil("seek $percent") {
                        check(player.playerError == null) { player.playerError.toString() }
                        player.playbackState == Player.STATE_READY && player.currentPosition in pos..pos + 1500 &&
                            player.videoDecoderCounters!!.renderedOutputBufferCount > frames
                    }
                    report("Seek $percent%: frame within ${SystemClock.elapsedRealtime() - seekTime} ms")
                    onUi { player.pause() }
                }
                onUi {
                    player.play()
                    activity.startActivity(Intent(activity, MainActivity::class.java))
                }
                waitUntil("lock after activity switch") { activity.page is Page.Password }
                check(runCatching { session.ensureOpen() }.exceptionOrNull() is SessionClosed)
                report("Activity switch revoked access and required password")
            }
        }
        root.listFiles()?.forEach {
            if (it.isDirectory) it.listFiles()?.forEach { child -> child.delete() }
            it.delete()
        }
        root.delete()
        val error = result.exceptionOrNull()
        finish(if (error == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply {
                val name = if (launcherProbe != null) "launcher" else if (deletion) "deletion" else if (collection) "collection" else if (pickerOnly) "picker" else "playback"
                putString("stream", error?.stackTraceToString() ?: "\nPASS: $name probe\n")
            })
    }

    private fun checkCollectionPickers(activity: VaultActivity, synthetic: Vault) {
        check(synthetic.disk !is FolderDisk)
        val folder = synthetic.entries.single { it.folder }.id
        onUi { activity.display(synthetic); activity.go(folder) }
        val calculator = activity.appearance == LauncherStyle.CALCULATOR
        val initialAuth = activity.authVersion
        val launched = java.util.concurrent.CopyOnWriteArrayList<Intent>()
        val uri = Uri.parse("content://probe/selected.mp4")
        var cancel = false
        var screenOff = false
        val monitor = object : ActivityMonitor() {
            override fun onStartActivity(intent: Intent): ActivityResult {
                launched.add(intent)
                check(activity.screen == Route.PICKING)
                if (Build.VERSION.SDK_INT >= 29) activity.onTopResumedActivityChanged(false)
                if (screenOff) activity.screenTurnedOff()
                if (cancel) return ActivityResult(Activity.RESULT_CANCELED, null)
                return ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        addMonitor(monitor)
        try {
            for (gallery in listOf(true, true, false)) {
                onUi { activity.dialog("add"); activity.pick(gallery) }
                waitUntil("import options") { activity.screen == Route.LIBRARY && activity.sheet == "mode" }
                onUi {
                    check(activity.vault === synthetic && activity.directory == folder && activity.selectedCount == 1)
                    check(!activity.calculatorLocked && activity.authVersion == initialAuth)
                    activity.back()
                }
                check(launched.last().action != Intent.ACTION_OPEN_DOCUMENT_TREE)
                if (gallery && Build.VERSION.SDK_INT >= 33)
                    check(launched.last().action == android.provider.MediaStore.ACTION_PICK_IMAGES)
                if (!gallery) check(launched.last().action == Intent.ACTION_OPEN_DOCUMENT && launched.last().type == "*/*")
            }
            check(launched.size == 3)
            cancel = true
            onUi { activity.pick(false) }
            waitUntil("cancel picker") { activity.screen == Route.LIBRARY && activity.sheet.isEmpty() }
            check(onUi { activity.vault === synthetic && activity.directory == folder && !activity.calculatorLocked })
            cancel = false
            onUi {
                activity.retry = Batch(listOf(uri.toString()), folder, false, Entry(newId(), folder, "test", "video/mp4"))
                activity.pick(false, reselect = true)
            }
            waitUntil("reselect") { activity.sheet == "resume" }
            onUi {
                check(activity.vault === synthetic && !activity.calculatorLocked && activity.authVersion == initialAuth)
                activity.back()
                activity.retry = null
            }
            report("Gallery, Files, cancellation and reselect retained the same unlocked folder. Calculator: $calculator")
            screenOff = true
            onUi { activity.pick(true) }
            waitUntil("screen off during selection") { activity.vault == null && activity.screen != Route.PICKING }
            waitForIdleSync()
            onUi {
                check(activity.sheet.isEmpty() && activity.calculatorLocked == calculator)
                check(activity.screen == Route.UNLOCK || activity.screen == Route.START)
            }
            check(runCatching { synthetic.checkOpen() }.exceptionOrNull() is SessionClosed)
            report("Screen off revoked vault access during import selection")
        } finally {
            removeMonitor(monitor)
            if (!calculator) onUi { activity.home() }
        }
    }

    private fun checkCollection(root: File, settingsOnly: Boolean = false) {
        if (settingsOnly) check(targetContext.packageName == "dev.hiddenbox.prototype.launcherprobe" && safFolder == null)
        if (launcherProbe == "calculator") {
            // Use only a synthetic location in the isolated test installation.
            check(targetContext.getSharedPreferences("collection", Activity.MODE_PRIVATE).edit()
                .putString("folder", "content://com.android.externalstorage.documents/tree/primary%3Aprobe/document/primary%3Aprobe").commit())
        }
        fun storage(name: String): Bucket {
            val dir = root.resolve(name)
            check(dir.mkdir())
            return object : Bucket {
                override fun names() = dir.list()!!.toSet()
                override fun create(name: String) = dir.resolve(name).apply { check(createNewFile()) }.outputStream()
                override fun open(name: String) = Files.newByteChannel(dir.resolve(name).toPath())
                override fun remove(name: String) { Files.deleteIfExists(dir.resolve(name).toPath()) }
            }
        }
        if (deletionModel) return checkDeletionModel(storage("delete"))
        val activity = startActivitySync(Intent(targetContext, VaultActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as VaultActivity
        waitUntil("load local vault links") { activity.screen != Route.LOADING }
        check(!activity.linksFailed)
        if (!settingsOnly) {
            waitUntil("unlocked window") { activity.hasWindowFocus() }
            val archive = activity.packageManager.readUpdateApk(File(activity.packageCodePath))
            check(archive.id == activity.packageName && archive.version == BuildConfig.VERSION_NAME)
            check(archive.signers.isNotEmpty()) { "Missing signer in APK archive" }
            report("Update check: Android read package, version and signing certificate from base APK")
            onUi { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        val parent = safFolder?.let { testName ->
            require(testName.matches(Regex("HB-Test-[a-f0-9]{8}")))
            val id = "primary:Documents/$testName"
            val initial = android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", id)
            val selected = java.util.concurrent.ArrayBlockingQueue<androidx.activity.result.ActivityResult>(1)
            val picker = onUi {
                activity.activityResultRegistry.register("hb_test_tree",
                    androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { selected.offer(it) }
            }
            onUi {
                picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, initial))
            }
            val choice = selected.poll(150, java.util.concurrent.TimeUnit.SECONDS)
            onUi { picker.unregister() }
            val tree = checkNotNull(choice?.data?.data).directory()
            val chosen = android.provider.DocumentsContract.getDocumentId(tree).trimEnd('/')
            check(chosen == id || chosen == "primary:Documents") { "A different directory was selected. No files written." }
            android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id).also {
                check(FolderDisk(activity, it).names().isEmpty()) { "Test folder is not empty" }
            }
        }
        val disk = if (parent == null) storage("work") else FolderDisk.fresh(activity, parent)
        val key = "я".toByteArray()
        if (!settingsOnly && parent == null) {
            val pickerVault = Vault.create(storage("picker"), activity.crypto, key)
            pickerVault.mkdir(ROOT, "Test")
            checkCollectionPickers(activity, pickerVault)
        }
        val v = Vault.create(disk, activity.crypto, key)
        if (settingsOnly) {
            v.mkdir(ROOT, "Тест")
            val before = disk.names()
            if (launcherProbe == "calculator" || launcherProbe == "reenter") {
                checkCalculator(activity, v, launcherProbe == "reenter")
                check(disk.names() == before)
                return
            }
            onUi { activity.display(v) }
            onUi { activity.preferencesScreen(); activity.appearanceScreen() }
            waitForIdleSync()
            onUi {
                check(activity.screen == Route.APPEARANCE)
                activity.back()
                check(activity.screen == Route.SETTINGS && activity.appearance == LauncherStyle.BOX)
                activity.appearanceScreen()
                activity.applyAppearance(LauncherStyle.NOTES)
                check(activity.screen == Route.SETTINGS && activity.appearance == LauncherStyle.NOTES)
                activity.appearanceScreen()
                activity.applyAppearance(LauncherStyle.BOX)
                check(activity.appearance == LauncherStyle.BOX)
                activity.back()
                check(activity.screen == Route.LIBRARY && activity.vault === v)
            }
            check(disk.names() == before)
            onUi { activity.lock() }
            report("Settings navigation, apply, restore and unmodified vault passed")
            return
        }
        val checkpoint = object : Journal {
            var data: ByteArray? = null
            override fun read() = data
            override fun write(data: ByteArray?) { this.data = data }
        }
        fun add(f: File, type: String): Entry {
            val e = v.receive(Batch(listOf("input"), ROOT, false), checkpoint, f.name, type,
                { f.inputStream() }, {}, { _, _, _ -> }, ::makePreview)
            v.save(null, checkpoint)
            check(f.delete())
            return e
        }
        val video = File(root, "Test.mp4")
        generate(video)
        val clip = add(video, "video/mp4")
        check(clip.preview.isNotEmpty())
        val png = File(root, "Test.png")
        val bitmap = android.graphics.Bitmap.createBitmap(320, 180, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.CYAN)
        png.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        val photo = add(png, "image/png")
        check(photo.preview.isNotEmpty())
        v.reader(photo).use { check(decodePhoto(it).width == 320) }
        val txt = "a".repeat(16383) + "🌍 Текст"
        val note = add(File(root,"Test.txt").apply { writeText(txt) }, "text/plain")
        v.reader(note).use { check(readPage(it, 0) + readPage(it, 1) == txt) }
        v.mkdir(ROOT, "Проверка")
        report("Encrypted previews, image, split UTF-8 pages and folder creation passed")
        val copy = if (parent == null) storage("copy") else FolderDisk.fresh(activity, parent, true)
        v.duplicate(copy, activity.crypto, true, {}, { _, _ -> }).close()
        val restored = Vault.unlock(if (copy is FolderDisk) FolderDisk(activity, copy.folder) else copy, activity.crypto, key).use { backup ->
            check(backup.backup)
            backup.duplicate(if (parent == null) storage("restored") else FolderDisk.fresh(activity, parent), activity.crypto, false, {}, { _, _ -> })
        }
        v.close()
        check(restored.entries.size == 4)
        report("Full backup and verified restore passed")
        if (parent != null) {
            val testFile = android.provider.DocumentsContract.createDocument(activity.contentResolver,
                parent, "text/plain", "test-export.txt")!!
            activity.contentResolver.openOutputStream(testFile)!!.use { restored.export(note, it, {}, { _, _, _ -> }) }
            check(activity.sourceStream(testFile).bufferedReader().use { it.readText() } == txt)
            check(android.provider.DocumentsContract.deleteDocument(activity.contentResolver, testFile))
            report("System DocumentsProvider: verified export passed")
        }
        onUi { activity.display(restored) }
        waitForIdleSync()
        for (entry in listOf(photo, note)) {
            onUi { activity.open(entry) }
            waitForIdleSync()
            SystemClock.sleep(350)
            onUi { activity.back() }
        }
        if (deletion) checkDeletion(activity, restored, note, photo, clip)
        onUi { activity.open(clip) }
        waitUntil("collection player") {
            val p = activity.player
            p != null && p.isPlaying && (p.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
        }
        onUi { activity.full(true); activity.player!!.seekTo(9000) }
        waitUntil("full screen seek") {
            val p = activity.player
            p != null && p.currentPosition > 9120 && p.isPlaying && activity.fullscreen
        }
        onUi {
            if (parent == null) activity.startActivity(Intent(activity, MainActivity::class.java))
            else { activity.back(); activity.back(); activity.lock() }
        }
        waitUntil("lock after leaving") { activity.vault == null && activity.player == null && activity.items.isEmpty() }
        check(runCatching { restored.checkOpen() }.exceptionOrNull() is SessionClosed)
        report("Collection UI, full-screen playback, seek and lock passed")
        if (parent != null) {
            for (bucket in listOf(disk, copy, restored.disk)) {
                val test = bucket as FolderDisk
                val own = test.names()
                check(own.all { it == HEADER || it.matches(Regex("[so]-[0-9a-f-]+")) })
                own.forEach { test.remove(it) }
                check(test.names().isEmpty())
                check(android.provider.DocumentsContract.deleteDocument(activity.contentResolver, test.folder))
            }
            report("Removed generated fixtures from test directory")
        }
    }

    private fun checkDeletionModel(disk: Bucket) {
        check(safFolder == null && disk !is FolderDisk)
        val crypto = VideoBox(PasswordKey { password, salt ->
            com.lambdapioneer.argon2kt.Argon2Kt().hash(com.lambdapioneer.argon2kt.Argon2Mode.ARGON2_ID,
                password, salt, 3, 65536, 4, 32).rawHashAsByteArray()
        })
        val key = "test".toByteArray()
        Vault.create(disk, crypto, key).use { v ->
            val journal = object : Journal {
                override fun read(): ByteArray? = null
                override fun write(data: ByteArray?) {}
            }
            fun add(name: String, folder: String = ROOT) = v.receive(
                Batch(listOf("test"), folder, false), journal, name, "text/plain",
                { name.byteInputStream() }, {}, { _, _, _ -> })
            v.mkdir(ROOT, "Test")
            val folder = v.entries.single()
            val child = add("child", folder.id)
            val first = add("first")
            val second = add("second")
            val retained = add("keep")
            val beforePreview = disk.names()
            check(v.deletionTargets(setOf(first.id)).single().id == first.id)
            check(beforePreview == disk.names())
            check(v.delete(setOf(first.id)))
            val ids = setOf(folder.id, second.id, child.id)
            check(v.deletionTargets(ids).size == 3)
            check(v.delete(ids))
            val names = disk.names()
            check((first.objects + second.objects + child.objects).none { it in names })
            v.requirePublished(retained)
        }
        Vault.unlock(disk, crypto, key).use {
            val retained = it.entries.single()
            check(retained.name == "keep")
            it.reader(retained).use { reader -> reader.verify({}, {}) }
        }
        report("Deletion model: preview, single and recursive batch removal and verified reopen passed")
    }

    // Only the synthetic restored collection in the test cache is eligible.
    private fun checkDeletion(activity: VaultActivity, restored: Vault, note: Entry, photo: Entry, clip: Entry) {
        check(safFolder == null && restored.disk !is FolderDisk)
        fun press(label: String) {
            val deadline = SystemClock.elapsedRealtime() + 6000
            val automation = uiAutomation
            fun find(node: android.view.accessibility.AccessibilityNodeInfo): android.view.accessibility.AccessibilityNodeInfo? {
                if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    find(child)?.let { return it }
                }
                return null
            }
            do {
                waitForIdleSync()
                val window = automation.rootInActiveWindow
                if (window != null && window.packageName?.toString() == targetContext.packageName) {
                    var node = find(window)
                    while (node != null && !node.isClickable) node = node.parent
                    if (node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) return
                }
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < deadline)
            error("Button not found: $label, route=${activity.screen}, sheet=${activity.sheet}, focus=${activity.hasWindowFocus()}")
        }
        onUi { activity.open(note) }
        press("Удалить из хранилища")
        press("Отмена")
        waitUntil("cancel deletion") { activity.sheet.isEmpty() && activity.screen == Route.VIEW }
        restored.requirePublished(note)
        press("Удалить из хранилища")
        press("Удалить навсегда")
        waitUntil("delete in viewer") { activity.screen == Route.LIBRARY && activity.items.size == 3 }
        check(note.objects.none { it in restored.disk.names() })
        report("Viewer: cancel preserved the file, confirmation removed the encrypted data")
        press("Выбрать")
        press("Выбрать все")
        waitUntil("select all") { activity.selection?.size == 3 }
        press(clip.name)
        waitUntil("exclude video") { activity.selection?.size == 2 && clip.id !in activity.selection.orEmpty() }
        press("Удалить выбранное")
        press("Отмена")
        waitUntil("keep selection") { activity.sheet.isEmpty() && activity.selection?.size == 2 }
        restored.requirePublished(photo)
        press("Удалить выбранное")
        press("Удалить навсегда")
        waitUntil("delete selected") {
            activity.screen == Route.LIBRARY && activity.selection == null && activity.items.singleOrNull()?.id == clip.id
        }
        check(photo.objects.none { it in restored.disk.names() })
        restored.requirePublished(clip)
        report("Selection, cancel, folder and photo deletion including preview, retained video passed")
    }

    private fun checkCalculator(activity: VaultActivity, synthetic: Vault, restart: Boolean) {
        val gate = activity.codeGate
        fun verify(input: String): Boolean = runBlocking(Dispatchers.Main) {
            val number = input.fold(Calculator()) { calc, key -> calc.press(key.toString()) }
            number.candidate?.let { gate.checkCode(it) } ?: false
        }
        fun save(code: String) = runBlocking(Dispatchers.Main) { activity.saveCalculatorCode(code) }
        if (!restart) {
            onUi {
                activity.display(synthetic)
                activity.preferencesScreen()
                activity.appearanceScreen()
                activity.applyAppearance(LauncherStyle.CALCULATOR)
                check(activity.screen == Route.CODE && activity.appearance == LauncherStyle.BOX)
                activity.back()
                check(activity.screen == Route.APPEARANCE)
                activity.applyAppearance(LauncherStyle.CALCULATOR)
            }
            check(!save("123"))
            check(save("012789"))
            check(runCatching { synthetic.checkOpen() }.isFailure)
            report("Calculator setup, cancel, validation and immediate lock passed")
        }
        waitForIdleSync()
        check(onUi { activity.calculatorLocked && activity.vault == null && activity.appearance == LauncherStyle.CALCULATOR })
        if (!restart) renderKeypad(activity)
        check(!verify("12789"))
        check(!verify("012788"))
        check(!verify("12788+1="))
        check(onUi { activity.calculatorLocked })
        check(verify("012789"))
        check(onUi { !activity.calculatorLocked && activity.screen == Route.UNLOCK && activity.vault == null })
        onUi { activity.back(); check(activity.calculatorLocked) }
        report("Wrong code, leading zero, expression, second authentication and relock passed")
        if (!restart) {
            check(verify("012789"))
            checkCollectionPickers(activity, Vault.unlock(synthetic.disk, activity.crypto, "я".toByteArray()))
        }
        if (restart) {
            check(verify("012789"))
            onUi {
                activity.display(synthetic)
                activity.preferencesScreen()
                activity.appearanceScreen()
                check(activity.sheet == "confirmAppearance")
            }
            fun confirm(code: String) = runBlocking(Dispatchers.Main) { activity.confirmLauncher(code) }
            check(!confirm("12789"))
            check(confirm("012789"))
            onUi {
                check(activity.screen == Route.APPEARANCE)
                activity.back()
                activity.editCalculatorCode()
                check(activity.sheet == "confirmCode")
            }
            check(confirm("012789"))
            onUi {
                activity.back()
                check(activity.screen == Route.SETTINGS && !activity.calculatorLocked)
                activity.editCalculatorCode()
            }
            check(confirm("012789"))
            check(save("007893"))
            check(!verify("012789"))
            check(verify("007893"))
            onUi {
                activity.home()
                check(!activity.calculatorLocked && activity.commonLogin && activity.vault == null)
                activity.lock()
                check(activity.calculatorLocked)
            }
            check(Launcher(activity).select(LauncherStyle.BOX))
            report("Cold start, change code and rejection of previous code passed")
        }
    }

    // Render a new, empty calculator composable in the isolated test app. No screen capture.
    private fun renderKeypad(activity: VaultActivity) {
        check(targetContext.packageName == "dev.hiddenbox.prototype.launcherprobe")
        val isolated = CalculatorGate(activity)
        val view = onUi { androidx.compose.ui.platform.ComposeView(activity) }
        try {
            onUi {
                activity.findViewById<android.view.ViewGroup>(android.R.id.content).addView(view)
                view.setContent { CalculatorScreen(isolated) }
                val scale = activity.resources.displayMetrics.density
                fun measure(dp: Int) = android.view.View.MeasureSpec.makeMeasureSpec(
                    (dp * scale).toInt(), android.view.View.MeasureSpec.EXACTLY)
                for ((w, h) in listOf(740 to 368, 700 to 766, 368 to 740)) {
                    view.measure(measure(w), measure(h))
                    view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                    val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(bitmap)
                    canvas.scale(1f / scale, 1f / scale)
                    view.draw(canvas)
                    File(targetContext.cacheDir, "keypad-$w.png").outputStream().use {
                        check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                }
                // Test-only local touches on the last 368x740 dp preview. No device input injection.
                fun tap(x: Int, y: Int) {
                    val time = SystemClock.uptimeMillis()
                    for (kind in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                        val event = android.view.MotionEvent.obtain(time, time, kind, x * scale, y * scale, 0)
                        try { check(view.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                }
                tap(142, 684); tap(52, 588); tap(142, 588)
                tap(52, 396); tap(142, 396); tap(228, 396); tap(314, 684)
            }
            waitUntil("local calculator keypad entry") { isolated.admitted }
            check(onUi { activity.calculatorLocked })
            report("Compose calculator keypad and equals button passed")
        } finally {
            onUi {
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                view.disposeComposition()
            }
        }
    }

    private fun generate(file: File) {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val mux = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 16_000_000)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val random = Random(31)
            val pixels = ByteArray(1280 * 720 * 3 / 2) { 128.toByte() }
            val strip = ByteArray(1280 * 96)
            val deadline = SystemClock.elapsedRealtime() + 60000
            var track = -1
            var frame = 0
            while (true) {
                check(SystemClock.elapsedRealtime() < deadline)
                if (frame <= 360) {
                    val idx = codec.dequeueInputBuffer(5000)
                    if (idx >= 0) {
                        val pts = frame * 1000000L / 30
                        if (frame == 360) codec.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        else {
                            // Moving grayscale band, textured to keep the clip larger than one part.
                            for (row in 0 until 720) {
                                pixels.fill((36 + row / 6).toByte(), row * 1280, (row + 1) * 1280)
                            }
                            random.nextBytes(strip)
                            strip.copyInto(pixels, 1280 * (frame * 623 / 360))
                            codec.getInputBuffer(idx)!!.apply { clear(); put(pixels) }
                            codec.queueInputBuffer(idx, 0, pixels.size, pts, 0)
                        }
                        frame++
                    }
                }
                val output = codec.dequeueOutputBuffer(info, 5000)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = mux.addTrack(codec.outputFormat)
                    mux.start()
                } else if (output >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        mux.writeSampleData(track, codec.getOutputBuffer(output)!!, info)
                    }
                    codec.releaseOutputBuffer(output, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            mux.stop()
            codec.stop()
        } finally {
            codec.release()
            mux.release()
        }
    }
}
