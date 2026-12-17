package com.K1rAQu.Machlator

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import java.io.File

/**
 * Components shared by every game, kept in the app's own storage: Vulkan driver packages ([DriverStore]) and the
 * player's Lossless.dll for LSFG frame generation. The launcher's Components tab installs and removes them; a game's
 * screen only chooses among what is installed.
 */
object Components {
    /** The player's own Lossless.dll, copied into the app's data (never part of the APK). */
    fun lsfgDll(ctx: Context): File = File(GameLibrary.sharedLsfgDir(ctx), "Lossless.dll")

    fun displayName(ctx: Context, uri: Uri): String {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    /** Unpacks an adrenotools driver package picked by the player; [then] runs on the UI thread after either outcome. */
    fun installDriver(activity: Activity, uri: Uri, then: (DriverStore.Driver?) -> Unit) {
        val name = displayName(activity, uri)
        val progress = AlertDialog.Builder(activity)
            .setTitle(tr("Installing the driver", "Установка драйвера", "Встановлення драйвера", "正在安装驱动"))
            .setMessage(tr("Unpacking $name…", "Распаковка $name…", "Розпакування $name…", "正在解压 $name…"))
            .setCancelable(false)
            .show()
        Thread {
            val result = runCatching { DriverStore.install(activity, uri, name) }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                progress.dismiss()
                result.onSuccess { d ->
                    Toast.makeText(activity, tr("Installed: ${d.name}", "Установлен: ${d.name}", "Встановлено: ${d.name}", "已安装：${d.name}"), Toast.LENGTH_LONG).show()
                    then(d)
                }.onFailure { e ->
                    AlertDialog.Builder(activity)
                        .setTitle(tr("Could not install", "Не удалось установить", "Не вдалося встановити", "无法安装"))
                        .setMessage("$name\n\n${e.message ?: e.javaClass.simpleName}")
                        .setPositiveButton("OK", null)
                        .show()
                    then(null)
                }
            }
        }.start()
    }

    fun confirmDeleteDriver(activity: Activity, d: DriverStore.Driver, then: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(tr("Delete the driver?", "Удалить драйвер?", "Видалити драйвер?", "删除驱动？"))
            .setMessage(tr("${d.name}\n\nThe driver's files will be deleted from the app's storage. Games that use it " +
                "go back to the system driver.",
                "${d.name}\n\nФайлы драйвера будут удалены из памяти приложения. Игры, которые его используют, " +
                    "вернутся на системный драйвер.",
                "${d.name}\n\nФайли драйвера буде видалено з пам'яті застосунку. Ігри, які його використовують, " +
                "повернуться на системний драйвер.", "${d.name}\n\n将从应用存储中删除该驱动的文件。使用该驱动的游戏将改回系统驱动。"))
            .setPositiveButton(tr("Delete", "Удалить", "Видалити", "删除")) { _, _ ->
                if (!DriverStore.delete(activity, d.id)) {
                    Toast.makeText(activity, tr("Could not delete", "Не удалось удалить", "Не вдалося видалити", "无法删除"), Toast.LENGTH_SHORT).show()
                }
                then()
            }
            .setNegativeButton(tr("Cancel", "Отмена", "Скасувати", "取消"), null)
            .show()
    }

    /** Copies the picked file into the app's data after checking that it is a Windows DLL; [then] on the UI thread. */
    fun installLsfgDll(activity: Activity, uri: Uri, then: () -> Unit) {
        val name = displayName(activity, uri)
        Thread {
            val result = runCatching {
                val dir = GameLibrary.sharedLsfgDir(activity).apply { mkdirs() }
                val tmp = File(dir, "Lossless.dll.tmp")
                activity.contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    ?: error(tr("the file cannot be opened", "файл не открывается", "файл не відкривається", "无法打开文件"))
                val head = ByteArray(2)
                tmp.inputStream().use { it.read(head) }
                if (tmp.length() < 64 * 1024 || head[0] != 'M'.code.toByte() || head[1] != 'Z'.code.toByte()) {
                    tmp.delete()
                    error(tr("this is not Lossless.dll (no MZ header, or the file is too small)",
                        "это не Lossless.dll (нет заголовка MZ или файл слишком мал)",
                        "це не Lossless.dll (немає заголовка MZ або файл замалий)", "这不是 Lossless.dll（缺少 MZ 文件头，或文件过小）"))
                }
                val target = lsfgDll(activity)
                target.delete()
                // The translated shaders belong to the previous file.
                File(dir, "shaders.cache").delete()
                if (!tmp.renameTo(target)) error(tr("could not save the file", "не удалось сохранить файл", "не вдалося зберегти файл", "无法保存文件"))
                target.length()
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.onSuccess { size ->
                    Toast.makeText(activity, tr("$name installed (${sizeText(size)})", "$name установлен (${sizeText(size)})",
                        "$name встановлено (${sizeText(size)})", "$name 已安装（${sizeText(size)}）"),
                        Toast.LENGTH_LONG).show()
                }.onFailure { e ->
                    AlertDialog.Builder(activity).setTitle("Lossless.dll").setMessage("$name: ${e.message}")
                        .setPositiveButton("OK", null).show()
                }
                then()
            }
        }.start()
    }

    fun deleteLsfg(ctx: Context) {
        GameLibrary.sharedLsfgDir(ctx).deleteRecursively()
    }

    /** Asks first, like the drivers: the file is the player's own and has to be found again to bring LSFG back. */
    fun confirmDeleteLsfg(activity: Activity, then: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(tr("Delete Lossless.dll?", "Удалить Lossless.dll?", "Видалити Lossless.dll?", "删除 Lossless.dll？"))
            .setMessage(tr("The file and the shaders translated from it will be deleted from the app's storage. LSFG frame " +
                "generation will be unavailable until the file is chosen again.",
                "Файл и переведённые из него шейдеры будут удалены из памяти приложения. Генерация кадров LSFG будет " +
                    "недоступна, пока файл не выбран снова.",
                "Файл і перекладені з нього шейдери буде видалено з пам'яті застосунку. Генерація кадрів LSFG буде " +
                "недоступна, доки файл не вибрано знову.", "该文件及由其转换的着色器将从应用存储中删除。在重新选择文件之前，LSFG 帧生成将不可用。"))
            .setPositiveButton(tr("Delete", "Удалить", "Видалити", "删除")) { _, _ ->
                deleteLsfg(activity)
                then()
            }
            .setNegativeButton(tr("Cancel", "Отмена", "Скасувати", "取消"), null)
            .show()
    }

    /** The sets of QNN libraries for FSR 4 Lite on the NPU ([NpuPacks]): downloaded here or installed from a file. */
    fun npuArch(): String? = NpuFiles.archOf(SocNames.model)
    fun npuPacks(ctx: Context): List<NpuPacks.Pack> = NpuPacks.list(ctx.filesDir)
    fun npuPack(ctx: Context): NpuPacks.Pack? = NpuPacks.active(ctx.filesDir, npuArch())

    /** The phone may have an NPU the files are for: any Qualcomm chip, whether or not its model is known here. */
    fun npuPossible(): Boolean = npuArch() != null || SocNames.vendor == "Qualcomm"

    /** Said of a set that is not made for this chip's NPU; null when it is, or when the chip is not known. */
    fun npuWarning(arch: String): String? {
        val chip = npuArch()
        return if (chip == null || chip == arch) null
        else tr("For Hexagon V$arch, and this phone has V$chip: it will most likely not start, and the GPU will do the work",
            "Для Hexagon V$arch, а в этом телефоне V$chip: скорее всего не запустится, и работать будет видеоядро",
            "Для Hexagon V$arch, а в цьому телефоні V$chip: найімовірніше не запуститься, і працюватиме відеоядро", "适用于 Hexagon V$arch，而此手机为 V$chip：很可能无法启动，且会由 GPU 来完成工作")
    }

    /** Which of the installed sets to use. */
    fun chooseNpuPack(activity: Activity, then: () -> Unit) {
        val packs = npuPacks(activity)
        val current = npuPack(activity)?.id
        AlertDialog.Builder(activity)
            .setTitle(tr("NPU files", "Файлы для NPU", "Файли для NPU", "NPU 文件"))
            .setSingleChoiceItems(packs.map { npuLabel(it) }.toTypedArray(), packs.indexOfFirst { it.id == current }) { dialog, which ->
                NpuPacks.choose(activity.filesDir, packs[which].id)
                dialog.dismiss()
                then()
            }
            .setNegativeButton(tr("Cancel", "Отмена", "Скасувати", "取消"), null)
            .show()
    }

    private fun npuLabel(p: NpuPacks.Pack) =
        p.title + (if (p.downloaded) "" else tr(" · from a file", " · из файла", " · з файлу", " · 来自文件"))

    /** The Hexagon version to download the files for, when the phone's own is not known here or another is to be tried. */
    fun chooseNpuArch(activity: Activity, then: () -> Unit) {
        val chip = npuArch()
        val archs = NpuFiles.archs
        val items = archs.map {
            "Hexagon V$it · " + sizeText(NpuFiles.downloadBytes(it)) +
                (if (it == chip) tr(" · this phone", " · этот телефон", " · цей телефон", " · 本机") else "")
        }
        AlertDialog.Builder(activity)
            .setTitle(tr("Version of the NPU", "Версия NPU", "Версія NPU", "NPU 版本"))
            .setItems(items.toTypedArray()) { _, which -> downloadNpu(activity, archs[which], then) }
            .setNegativeButton(tr("Cancel", "Отмена", "Скасувати", "取消"), null)
            .show()
    }

    /** Installs a set from a picked archive and makes it the one in use; [then] runs on the UI thread after either outcome. */
    fun installNpuPack(activity: Activity, uri: Uri, then: () -> Unit) {
        val name = displayName(activity, uri)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(tr("Installing the NPU files", "Установка файлов для NPU", "Встановлення файлів для NPU", "正在安装 NPU 文件"))
            .setMessage(name).setCancelable(false)
            .setNegativeButton(tr("Cancel", "Отмена", "Скасувати", "取消")) { _, _ -> cancelled.set(true) }
            .show()
        Thread({
            var shown = -1
            val result = runCatching {
                val total = activity.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
                } ?: 0L
                val input = activity.contentResolver.openInputStream(uri)
                    ?: error(tr("the file cannot be opened", "файл не открывается", "файл не відкривається", "无法打开文件"))
                val pack = input.use {
                    NpuPacks.install(activity.filesDir, name, it, total, npuArch(), { cancelled.get() || activity.isDestroyed }) { share ->
                        val percent = (share * 100).toInt()
                        if (percent != shown) {
                            shown = percent
                            activity.runOnUiThread { if (dialog.isShowing) dialog.setMessage("$name\n\n$percent %") }
                        }
                    }
                }
                NpuPacks.choose(activity.filesDir, pack.id)
                pack
            }
            result.onFailure { android.util.Log.w("MLR_NPU", "QNN files from a file: $it") }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (dialog.isShowing) dialog.dismiss()
                result.onSuccess { p ->
                    val warning = npuWarning(p.arch)
                    if (warning == null) Toast.makeText(activity, tr("Installed: ${p.title}", "Установлен: ${p.title}", "Встановлено: ${p.title}", "已安装：${p.title}"), Toast.LENGTH_LONG).show()
                    else AlertDialog.Builder(activity).setTitle(p.title).setMessage(warning).setPositiveButton("OK", null).show()
                }.onFailure { e ->
                    if ((e as? NpuPacks.Refused)?.why != NpuPacks.Why.CANCELLED) AlertDialog.Builder(activity)
                        .setTitle(tr("Could not install", "Не удалось установить", "Не вдалося встановити", "无法安装"))
                        .setMessage("$name\n\n${npuReason(e)}")
                        .setPositiveButton("OK", null)
                        .show()
                }
                then()
            }
        }, "mlr-npu-pack").start()
    }

    private fun npuReason(e: Throwable): String {
        val r = e as? NpuPacks.Refused ?: return e.message ?: e.javaClass.simpleName
        return when (r.why) {
            NpuPacks.Why.NOT_ARCHIVE -> tr("This is not an archive the app can read: .tzst, .tar, .tar.gz, .tar.xz, .zip or .aar is needed.",
                "Это не архив, который приложение умеет читать: нужен .tzst, .tar, .tar.gz, .tar.xz, .zip или .aar.",
                "Це не архів, який застосунок уміє читати: потрібен .tzst, .tar, .tar.gz, .tar.xz, .zip або .aar.", "这不是应用能读取的压缩包：需要 .tzst、.tar、.tar.gz、.tar.xz、.zip 或 .aar。")
            NpuPacks.Why.MISSING -> tr("The archive has no ${r.what}.", "В архиве нет ${r.what}.", "В архіві немає ${r.what}.", "压缩包中没有 ${r.what}。")
            NpuPacks.Why.WRONG_FILE -> tr("${r.what} is not for an Android phone.", "${r.what} не для телефона на Android.",
                "${r.what} не для телефона на Android.", "${r.what} 不适用于 Android 手机。")
            NpuPacks.Why.DAMAGED -> tr("The archive is damaged. ${r.what}", "Архив повреждён. ${r.what}", "Архів пошкоджено. ${r.what}", "压缩包已损坏。${r.what}").trim()
            NpuPacks.Why.TOO_BIG -> tr("${r.what} is too big.", "${r.what}: слишком большой файл.", "${r.what}: завеликий файл.", "${r.what} 太大。")
            NpuPacks.Why.CANCELLED -> tr("Cancelled", "Отменено", "Скасовано", "已取消")
        }
    }

    /** Says what will be downloaded, from where and under which licence, and does it on a yes; [then] on the UI thread. */
    fun downloadNpu(activity: Activity, arch: String, then: () -> Unit) {
        val down = sizeText(NpuFiles.downloadBytes(arch))
        val disk = sizeText(NpuFiles.diskBytes(arch))
        AlertDialog.Builder(activity)
            .setTitle(tr("Download the NPU files?", "Скачать файлы для NPU?", "Завантажити файли для NPU?", "下载 NPU 文件？") + " · V$arch")
            .setMessage(tr("Qualcomm's QNN runtime ${NpuFiles.VERSION}: $down to download, $disk in the app's storage.\n\n" +
                "It is Qualcomm's own software, not part of this app. It comes from Maven Central (repo1.maven.org), where " +
                "Qualcomm publishes it, under the ${NpuFiles.LICENSE_NAME}. By downloading it you accept that licence; its " +
                "text is on the page of the package and is saved with the files.",
                "QNN runtime ${NpuFiles.VERSION} от Qualcomm: скачать $down, в памяти приложения займёт $disk.\n\n" +
                    "Это программа Qualcomm, в приложение она не входит. Скачивается с Maven Central (repo1.maven.org), где её " +
                    "публикует сама Qualcomm, на условиях ${NpuFiles.LICENSE_NAME}. Скачивая, вы принимаете эту лицензию; её " +
                    "текст есть на странице пакета и сохранится вместе с файлами.",
                "QNN runtime ${NpuFiles.VERSION} від Qualcomm: завантажити $down, у пам'яті застосунку займе $disk.\n\n" +
                    "Це програма Qualcomm, до застосунку вона не входить. Завантажується з Maven Central (repo1.maven.org), де " +
                    "її публікує сама Qualcomm, на умовах ${NpuFiles.LICENSE_NAME}. Завантажуючи, ви приймаєте цю ліцензію; її " +
                    "текст є на сторінці пакета і збережеться разом із файлами.", "高通的 QNN 运行时 ${NpuFiles.VERSION}：需下载 $down，在应用存储中占用 $disk。\n\n这是高通自己的软件，不包含在本应用中。它来自 Maven Central（repo1.maven.org），由高通按 ${NpuFiles.LICENSE_NAME} 发布。下载即表示你接受该许可；许可文本在软件包页面中，并会随文件一起保存。"))
            .setPositiveButton(tr("Accept and download", "Принять и скачать", "Прийняти й завантажити", "接受并下载")) { _, _ -> fetchNpu(activity, arch, then) }
            .setNeutralButton(tr("Page of the package", "Страница пакета", "Сторінка пакета", "软件包页面")) { _, _ ->
                runCatching { activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(NpuFiles.PAGE))) }
            }
            .setNegativeButton(tr("Cancel", "Отмена", "Скасувати", "取消"), null)
            .show()
    }

    private fun fetchNpu(activity: Activity, arch: String, then: () -> Unit) {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val title = tr("Downloading the NPU files", "Скачиваю файлы для NPU", "Завантажую файли для NPU", "正在下载 NPU 文件")
        val dialog = AlertDialog.Builder(activity).setTitle(title).setMessage("0 %").setCancelable(false)
            .setNegativeButton(tr("Cancel", "Отмена", "Скасувати", "取消")) { _, _ -> cancelled.set(true) }
            .show()
        val dir = NpuPacks.downloadDir(activity.filesDir, arch)
        Thread({
            var shown = -1
            val result = runCatching {
                NpuFiles.install(dir, arch, NpuFiles.Http(), { cancelled.get() || activity.isDestroyed },
                    { NpuPacks.describe(it, NpuFiles.VERSION, arch, "") }) { share ->
                    val percent = (share * 100).toInt()
                    if (percent != shown) {
                        shown = percent
                        activity.runOnUiThread { if (dialog.isShowing) dialog.setMessage("$percent %") }
                    }
                }
            }
            result.onSuccess { NpuPacks.choose(activity.filesDir, dir.name) }
            result.onFailure { android.util.Log.w("MLR_NPU", "QNN runtime: $it") }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (dialog.isShowing) dialog.dismiss()
                result.onSuccess {
                    Toast.makeText(activity, tr("The NPU files are installed", "Файлы для NPU установлены", "Файли для NPU встановлено", "NPU 文件已安装"), Toast.LENGTH_LONG).show()
                }.onFailure { e ->
                    if (!cancelled.get()) AlertDialog.Builder(activity)
                        .setTitle(tr("Could not download", "Не удалось скачать", "Не вдалося завантажити", "无法下载"))
                        .setMessage(e.message ?: e.javaClass.simpleName)
                        .setPositiveButton("OK", null)
                        .show()
                }
                then()
            }
        }, "mlr-npu-files").start()
    }

    fun confirmDeleteNpu(activity: Activity, pack: NpuPacks.Pack, then: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(tr("Delete the NPU files?", "Удалить файлы для NPU?", "Видалити файли для NPU?", "删除 NPU 文件？"))
            .setMessage(npuLabel(pack) + "\n\n" + tr("Without files for this phone's NPU FSR 4 Lite runs on the GPU.",
                "Без файлов для NPU этого телефона FSR 4 Lite работает на видеоядре.",
                "Без файлів для NPU цього телефона FSR 4 Lite працює на відеоядрі.", "如果没有适用于此手机 NPU 的文件，FSR 4 Lite 会在 GPU 上运行。"))
            .setPositiveButton(tr("Delete", "Удалить", "Видалити", "删除")) { _, _ ->
                NpuPacks.delete(activity.filesDir, pack.id)
                then()
            }
            .setNegativeButton(tr("Cancel", "Отмена", "Скасувати", "取消"), null)
            .show()
    }

}
