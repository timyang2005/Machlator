package com.K1rAQu.Machlator

// The overlay's pages that tune the picture and the speed of the running game. Every change goes to the runtime at
// once (MachlatorJni.nativeSet*) and into LiveSettings; the line under a row's title says what the runtime does with
// the setting right now, and is refreshed twice a second while the panel is open (OverlayHost.ticks).

/**
 * What the player is told when the chosen FSR 3.1 frame generation cannot work (MachlatorJni.nativeGetFsrFgHint): the
 * game gives no motion vectors (its MetalFX upscaler is off; LSFG stands in when it can), or the vectors arrive and no
 * frame is made (a fault of ours: the log is needed). Null for code 0. The panel's status line and the game screen's
 * notice (GameActivity) say the same (user, 2026-12-09).
 */
internal object FsrFgHint {
    const val NONE = 0
    const val NO_VECTORS_LSFG = 1
    const val NO_VECTORS = 2
    const val NO_FRAMES = 3

    fun text(code: Int): String? = when (code) {
        NO_VECTORS_LSFG -> tr("FSR 3.1 frame generation needs the game's MetalFX upscaler: turn it on in the game's " +
            "graphics settings. LSFG makes the frames meanwhile.",
            "Генерации кадров FSR 3.1 нужен апскейлер MetalFX игры: включите его в настройках графики игры. " +
            "Пока кадры делает LSFG.",
            "Генерації кадрів FSR 3.1 потрібен апскейлер MetalFX гри: увімкніть його в налаштуваннях графіки гри. Поки " +
            "кадри робить LSFG.", "FSR 3.1 帧生成需要游戏的 MetalFX 升频器：请在游戏的图形设置中开启。此前由 LSFG 负责补帧。")
        NO_VECTORS -> tr("FSR 3.1 frame generation needs the game's MetalFX upscaler: turn it on in the game's " +
            "graphics settings. Until then no frames are added.",
            "Генерации кадров FSR 3.1 нужен апскейлер MetalFX игры: включите его в настройках графики игры. " +
            "Пока кадры не добавляются.",
            "Генерації кадрів FSR 3.1 потрібен апскейлер MetalFX гри: увімкніть його в налаштуваннях графіки гри. Поки " +
            "кадри не додаються.", "FSR 3.1 帧生成需要游戏的 MetalFX 升频器：请在游戏的图形设置中开启。在此之前不会添加补帧。")
        NO_FRAMES -> tr("FSR 3.1 frame generation gets the game's motion vectors but makes no frames: this is a " +
            "Machlator fault, please send the log.",
            "Генерация кадров FSR 3.1 получает векторы движения игры, но кадры не строит: это ошибка Machlator, " +
            "пришлите, пожалуйста, лог.",
            "Генерація кадрів FSR 3.1 отримує вектори руху гри, але кадри не будує: це помилка Machlator, надішліть, будь " +
            "ласка, лог.", "FSR 3.1 帧生成已获取游戏的运动矢量，但没有生成帧：这是 Machlator 的故障，请发送日志。")
        else -> null
    }
}

/** The picture: the upscaler, frame generation, the game's own frame generation, the frame limit, the screen's shape. */
internal object PicturePage {
    val builders: Map<String, OverlayBuilder> = mapOf(
        "upscaler" to ::upscaler, "frame_gen" to ::frameGen, "game_fg" to ::gameFg, "fps_limit" to ::fpsLimit,
        "screen_rate" to ::screenRate,
        "widescreen" to ::widescreen, "hdr" to ::hdr)

    /**
     * HDR output (user, 2026-12-12): off by default, switched here while the game runs. Off sends the swapchain back to
     * SDR at once; on gives HDR10 when the game asks for it, which a game may do only after it looks at the screen's
     * HDR again (its own HDR menu, or the next start).
     */
    @Suppress("UNUSED_PARAMETER")
    private fun hdr(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        h.switchRow(tr("HDR output", "Вывод HDR", "Виведення HDR", "HDR 输出"),
            tr("HDR10 on the screen when the game asks for it. If the picture turns grey or washed out, turn it off. " +
                "After turning it on, pick HDR in the game's settings again or restart the game.",
                "HDR10 на экране, когда игра его просит. Если картинка стала серой или блёклой — выключите. " +
                    "После включения заново выберите HDR в настройках игры или перезапустите её.",
                "HDR10 на екрані, коли гра його просить. Якщо картинка стала сірою або блідою — вимкніть. " +
                    "Після ввімкнення знову виберіть HDR у налаштуваннях гри або перезапустіть її.", "当游戏请求时，屏幕切换为 HDR10。如果画面变灰或发白，请关闭。开启后，请在游戏设置中重新选择 HDR，或重启游戏。"),
            live.hdrOutput) { on ->
            live.hdrOutput = on
            MachlatorJni.nativeSetHdrOutput(on && !h.facts.warmupRun)
            h.save()
        }
    }

    /** The upscaler select (user, 2026-12-10): MetalFX's implementation where the game runs it, else FSR 1 / SGSR 1. */
    private fun upscaler(h: OverlayHost, item: OverlayItem) {
        if (OverlayModel.spatialUpscalers(h.facts)) spatial(h) else metalFx(h, item)
    }

    /** The game's own MetalFX upscaler: which implementation runs it. */
    @Suppress("UNUSED_PARAMETER")
    private fun metalFx(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        val st = IntArray(9)  // nativeGetMtlfxState: [0] active, [1] implementation, [2..5] sizes
        val lite = IntArray(3)  // nativeGetFsr4Lite
        val choices = MtlfxUpscaler.choices()
        fun chosen() = MtlfxUpscaler.indexIn(choices, live.upscalerInUse())
        lateinit var row: OverlayRow
        val npuInstalled = Components.npuPack(h.activity) != null
        var npuRow: OverlayRow? = null
        var npuSwitch: android.widget.Switch? = null
        // FSR 3.1's own options: shown while it is the one that runs the upscaler.
        val fsrRows = ArrayList<OverlayRow>()
        fun fsrOptions() = MachlatorJni.nativeSetFsr3Options(live.fsrSharpness, live.fsrDeviceFilter, live.fsrHalfFlow)
        fun refresh() {
            MachlatorJni.nativeGetMtlfxState(st)
            val active = st[0] != 0
            val impl = st[1]
            val inUse = live.upscalerInUse()
            val liteText = if (MtlfxUpscaler.isLite(inUse)) MachlatorJni.nativeGetFsr4Lite(lite) else ""
            val implName = MtlfxUpscaler.label(impl)
            val wanted = MtlfxUpscaler.label(inUse)
            val sizes = "${st[2]}×${st[3]} → ${st[4]}×${st[5]}"
            val text = when {
                !active -> tr("Works when MetalFX is the upscaler chosen in the game's graphics menu; not in use now.",
                    "Работает, когда в графике игры выбран апскейлер MetalFX; сейчас не используется.",
                    "Працює, коли в графіці гри вибрано апскейлер MetalFX; зараз не використовується.", "当游戏的图形菜单选择 MetalFX 作为升频器时生效；当前未使用。")
                inUse == MtlfxUpscaler.OFF -> tr("Now: no upscaler, the frame is only enlarged, $sizes",
                    "Сейчас: без апскейлера, кадр просто увеличивается, $sizes",
                    "Зараз: без апскейлера, кадр просто збільшується, $sizes", "当前：未使用升频器，画面仅被放大，$sizes")
                MtlfxUpscaler.isLite(inUse) -> tr("Now: $implName, $sizes", "Сейчас: $implName, $sizes", "Зараз: $implName, $sizes", "当前：$implName，$sizes") +
                    "\nFSR 4 Lite: " + MtlfxUpscaler.liteLine(lite[0], lite[1], lite[2], liteText, inUse == MtlfxUpscaler.FSR4_LITE_NPU)
                impl != inUse && inUse != MtlfxUpscaler.OFF -> tr("Now: $implName ($wanted is not possible here, see the log), $sizes",
                    "Сейчас: $implName ($wanted здесь невозможен, см. лог), $sizes",
                    "Зараз: $implName ($wanted тут неможливий, див. лог), $sizes", "当前：$implName（此处无法使用 $wanted，详见日志），$sizes")
                else -> tr("Now: $implName, $sizes", "Сейчас: $implName, $sizes", "Зараз: $implName, $sizes", "当前：$implName，$sizes")
            }
            row.sub(text, when {
                !active -> Ui.MUTED
                MtlfxUpscaler.isLite(inUse) -> if (lite[0] == MtlfxUpscaler.LITE_FAILED) Ui.WARN else Ui.MUTED
                impl != inUse && inUse != MtlfxUpscaler.OFF -> Ui.WARN
                else -> Ui.MUTED
            })
            val fsr = inUse == MtlfxUpscaler.FSR3
            fsrRows.forEach { it.shown = fsr }
            npuRow?.shown = MtlfxUpscaler.isLite(inUse) && npuInstalled
        }
        val select = h.selectRow(tr("Upscaler", "Апскейлер", "Апскейлер", "升频器"), "", choices.map { MtlfxUpscaler.label(it) }, chosen()) { i ->
            // The Lite starts where its switch below says, also after another upscaler was tried in between.
            live.mtlfxUpscaler = if (choices[i] == MtlfxUpscaler.FSR4_LITE && npuSwitch?.isChecked == true) MtlfxUpscaler.FSR4_LITE_NPU
                else choices[i]
            MachlatorJni.nativeSetMtlfxUpscaler(live.mtlfxUpscaler)
            h.save()
            refresh()
        }
        row = select.row
        // Offered once its files are installed (Components in the launcher), so a phone without them has no dead switch.
        val npu = h.switchRow(tr("FSR 4 Lite on the NPU", "FSR 4 Lite на NPU", "FSR 4 Lite на NPU", "在 NPU 上运行 FSR 4 Lite"),
            tr("More FPS, slower controls: the picture comes one frame later. Off: FSR 4 Lite on the GPU, without that delay.",
                "Больше FPS, но отклик медленнее: картинка выходит на кадр позже. Выключено — FSR 4 Lite на видеоядре, без этой задержки.",
                "Більше FPS, але відгук повільніший: картинка виходить на кадр пізніше. Вимкнено — FSR 4 Lite на відеоядрі, без цієї затримки.", "帧率更高，但操作响应更慢：画面会晚一帧输出。关闭：FSR 4 Lite 在 GPU 上运行，没有该延迟。"),
            live.mtlfxUpscaler == MtlfxUpscaler.FSR4_LITE_NPU) { on ->
            if (MtlfxUpscaler.isLite(live.mtlfxUpscaler)) {
                live.mtlfxUpscaler = if (on) MtlfxUpscaler.FSR4_LITE_NPU else MtlfxUpscaler.FSR4_LITE
                MachlatorJni.nativeSetMtlfxUpscaler(live.mtlfxUpscaler)
                h.save()
                refresh()
            }
        }
        npuRow = npu.first
        npuSwitch = npu.second
        fsrRows += h.sliderRow(tr("FSR 3.1 sharpness", "Резкость FSR 3.1", "Різкість FSR 3.1", "FSR 3.1 锐度"), "", 0, 100, live.fsrSharpness, 5, { "$it %" },
            onChange = { v ->
                live.fsrSharpness = v
                fsrOptions()
            },
            onDone = { h.save() }).first
        fsrRows += h.switchRow(tr("GPU filter for FSR 3.1", "Фильтр видеоядра для FSR 3.1", "Фільтр відеоядра для FSR 3.1", "FSR 3.1 的 GPU 滤镜"),
            tr("Less work for the GPU, nearly the same picture. Off: AMD's own filter.",
                "Меньше работы видеоядру, картинка почти та же. Выключено — фильтр AMD.",
                "Менше роботи відеоядру, картинка майже та сама. Вимкнено — фільтр AMD.", "减少 GPU 开销，画面几乎相同。关闭：使用 AMD 自带滤镜。"), live.fsrDeviceFilter) { on ->
            live.fsrDeviceFilter = on
            fsrOptions()
            h.save()
        }.first
        h.ticks += { refresh() }
    }

    /**
     * A game that does not run a MetalFX upscaler: the present-time AMD FSR 1 or Qualcomm SGSR 1, real spatial upscalers in the
     * runtime (metal_runtime_present.inl). The surface then gets the screen's own size and the frame (the render size)
     * is enlarged into it; with "off" the phone stretches it as before.
     */
    private fun spatial(h: OverlayHost) {
        val live = h.live
        val f = h.facts
        // The size the frame is enlarged to: the screen's pixels at the game's aspect (GameActivity.surfaceSize).
        val b = h.activity.windowManager.currentWindowMetrics.bounds
        val sw = maxOf(b.width(), b.height())
        val sh = minOf(b.width(), b.height())
        val gw = f.renderWidth.coerceAtLeast(1)
        val gh = f.renderHeight.coerceAtLeast(1)
        var ow = sw
        var oh = (sw.toLong() * gh / gw).toInt()
        if (oh > sh) {
            oh = sh
            ow = (sh.toLong() * gw / gh).toInt()
        }
        ow = ow and 1.inv()
        oh = oh and 1.inv()
        val enlarges = ow > gw && oh > gh
        lateinit var sharp: OverlayRow
        lateinit var row: OverlayRow
        // The game's files have a MetalFX upscaler, but it has never run: where the other choices are.
        val later = if (!f.mfxNamed) "" else "\n" + tr("FSR 3.1 and SGSR 2 come here once the game runs MetalFX: turn it on in " +
            "its graphics settings if it has it.",
            "FSR 3.1 и SGSR 2 появятся здесь, когда игра запустит MetalFX: включите его в её настройках графики, если он " +
                "там есть.",
            "FSR 3.1 і SGSR 2 з'являться тут, коли гра запустить MetalFX: увімкніть його в її налаштуваннях графіки, якщо " +
                "він там є.", "等游戏运行 MetalFX 后，这里会出现 FSR 3.1 与 SGSR 2：如果游戏图形设置中有该功能，请开启。")
        // What the frames on the screen really went through, as the runtime tells it.
        val state = IntArray(7)
        fun now(): String {
            MachlatorJni.nativeGetPictureState(state)
            return OverlayModel.pictureLine(state)?.let { "\n" + it } ?: ""
        }
        fun paint() {
            val on = live.spatialUpscaler != LiveSettings.SPATIAL_OFF
            sharp.shown = on && enlarges
            row.sub(when {
                f.warmupRun -> tr("Not in the shader warm-up run.", "Не в прогреве шейдеров.", "Не в прогріві шейдерів.", "着色器预热运行中不可用。")
                !enlarges -> tr("The render size (${gw}×$gh) already fills the screen: nothing to enlarge.",
                    "Размер рендера (${gw}×$gh) уже не меньше экрана: увеличивать нечего.",
                    "Розмір рендера (${gw}×$gh) уже не менший за екран: збільшувати нічого.", "渲染尺寸（${gw}×$gh）已铺满屏幕：无需放大。")
                !on -> tr("${gw}×$gh is stretched by the phone. FSR 1 and SGSR 1 enlarge it to ${ow}×$oh themselves: " +
                    "sharper edges, a little GPU time.",
                    "${gw}×$gh растягивает телефон. FSR 1 и SGSR 1 увеличивают его до ${ow}×$oh сами: края чётче, " +
                    "немного времени GPU.",
                    "${gw}×$gh розтягує телефон. FSR 1 і SGSR 1 збільшують його до ${ow}×$oh самі: краї чіткіші, трохи " +
                    "часу GPU.", "${gw}×$gh 由手机拉伸。FSR 1 和 SGSR 1 会自行将其放大到 ${ow}×$oh：边缘更清晰，消耗少量 GPU 时间。")
                live.spatialUpscaler == LiveSettings.SPATIAL_FSR1 ->
                    tr("${gw}×$gh → ${ow}×$oh: EASU edge-aware scaling, then RCAS sharpening.",
                        "${gw}×$gh → ${ow}×$oh: масштабирование EASU по краям, затем резкость RCAS.",
                        "${gw}×$gh → ${ow}×$oh: масштабування EASU по краях, потім різкість RCAS.", "${gw}×$gh → ${ow}×$oh：EASU 边缘感知缩放，然后 RCAS 锐化。")
                else -> tr("${gw}×$gh → ${ow}×$oh in one pass, made for phone GPUs.",
                    "${gw}×$gh → ${ow}×$oh за один проход, сделан для GPU телефонов.",
                    "${gw}×$gh → ${ow}×$oh за один прохід, зроблений для GPU телефонів.", "${gw}×$gh → ${ow}×$oh，单次通道完成，专为手机 GPU 打造。")
            } + now() + later)
        }
        row = h.selectRow(tr("Upscaler", "Апскейлер", "Апскейлер", "升频器"), "", LiveSettings.SPATIAL_LABELS, live.spatialUpscaler,
            enabled = { i -> i == LiveSettings.SPATIAL_OFF || (enlarges && !f.warmupRun) },
            onDisabled = { h.toast(tr("Nothing to enlarge in this run", "В этом запуске увеличивать нечего", "У цьому запуску збільшувати нічого", "本次运行中无需放大")) }) { i ->
            live.spatialUpscaler = i
            h.save()
            h.onUpscaler()
            paint()
        }.row
        sharp = h.sliderRow(tr("Sharpness", "Резкость", "Різкість", "锐度"), "", 0, 100, live.spatialSharpness, 5, { "$it %" },
            onChange = { v ->
                live.spatialSharpness = v
                h.onUpscaler()
            },
            onDone = { h.save() }).first
        paint()
        h.ticks += { paint() }
    }

    /**
     * Frame generation (user, 2026-12-10): one select, off / LSFG / FSR 3.1. FSR 3.1 only for a game that runs a MetalFX
     * upscaler (it needs its motion vectors) and without a multiplier (it makes one frame per game frame); LSFG greyed
     * out without a Lossless.dll, its multiplier and settings shown only while it is chosen.
     */
    private fun frameGen(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        val f = h.facts
        val choices = OverlayModel.frameGenChoices(f)
        val labels = choices.map {
            when (it) {
                FrameGenChoice.OFF -> tr("Off", "Выкл", "Вимк", "关闭")
                FrameGenChoice.LSFG -> "LSFG"
                FrameGenChoice.FSR -> "FSR 3.1"
            }
        }
        if (f.warmupRun) {
            h.row(tr("Frame generation", "Генерация кадров", "Генерація кадрів", "帧生成"), tr("Unavailable in this run: the shader warm-up shows no game.",
                "Недоступна в этом запуске: прогрев шейдеров игру не показывает.",
                "Недоступна в цьому запуску: прогрів шейдерів гру не показує.", "本次运行不可用：着色器预热时不显示游戏画面。"), tag = h.tagOf(item))
            return
        }
        fun choice() = OverlayModel.frameGenChoice(live.frameGen, live.fgEngine == LiveSettings.FG_ENGINE_FSR, f)
        val lsfgRows = ArrayList<OverlayRow>()
        val fsrRows = ArrayList<OverlayRow>()
        fun paint() {
            val c = choice()
            lsfgRows.forEach { it.shown = c == FrameGenChoice.LSFG }
            fsrRows.forEach { it.shown = c == FrameGenChoice.FSR }
        }
        fun apply() {
            val engine = if (choice() == FrameGenChoice.FSR) LiveSettings.FG_ENGINE_FSR else LiveSettings.FG_ENGINE_LSFG
            MachlatorJni.nativeSetFrameGenEngine(engine)
            MachlatorJni.nativeSetFrameGen(live.frameGen, live.fgFlow, live.fgPerformance)
            MachlatorJni.nativeSetFsrUiFix(live.fsrUiHudless, live.fsrHudMask)
            h.save()
            paint()
        }
        val main = h.selectRow(tr("Frame generation", "Генерация кадров", "Генерація кадрів", "帧生成"), "", labels, choices.indexOf(choice()).coerceAtLeast(0),
            enabled = { i -> OverlayModel.frameGenEnabled(choices[i], f) },
            onDisabled = {
                h.toast(tr("LSFG needs a Lossless.dll chosen in the launcher (Components) before the game starts",
                    "Для LSFG нужен Lossless.dll, выбранный в лаунчере («Компоненты») до запуска игры",
                    "Для LSFG потрібен Lossless.dll, вибраний у лаунчері («Компоненти») до запуску гри", "LSFG 需要在启动游戏前于启动器（组件）中选择 Lossless.dll"), long = true)
            }) { i ->
            when (choices[i]) {
                FrameGenChoice.OFF -> live.frameGen = 0
                FrameGenChoice.LSFG -> {
                    live.fgEngine = LiveSettings.FG_ENGINE_LSFG
                    live.frameGen = live.lsfgMultiplier
                }
                FrameGenChoice.FSR -> {
                    live.fgEngine = LiveSettings.FG_ENGINE_FSR
                    live.frameGen = 2  // one generated frame per game frame
                }
            }
            apply()
        }.row
        lsfgRows += h.selectRow(tr("LSFG multiplier", "Множитель LSFG", "Множник LSFG", "LSFG 倍率"), "", LiveSettings.LSFG_MULTIPLIERS.map { "×$it" },
            LiveSettings.LSFG_MULTIPLIERS.indexOf(live.lsfgMultiplier).coerceAtLeast(0)) { i ->
            live.lsfgMultiplier = LiveSettings.LSFG_MULTIPLIERS[i]
            if (choice() == FrameGenChoice.LSFG) live.frameGen = live.lsfgMultiplier
            apply()
        }.row
        lsfgRows += h.selectRow(tr("LSFG mode", "Режим LSFG", "Режим LSFG", "LSFG 模式"), "", listOf(tr("Performance", "Скорость", "Швидкість", "性能"), tr("Quality", "Качество", "Якість", "画质")),
            if (live.fgPerformance) 0 else 1) { i ->
            live.fgPerformance = i == 0
            apply()
        }.row
        lsfgRows += h.selectRow(tr("Motion field resolution", "Разрешение поля движения", "Роздільність поля руху", "运动场分辨率"),
            tr("Lower is faster; higher follows fine motion better.", "Ниже — быстрее, выше — точнее мелкое движение.",
                "Нижче — швидше, вище — точніший дрібний рух.", "越低越快；越高越能捕捉细微运动。"),
            LiveSettings.FG_FLOW_VALUES.map { "$it %" }, LiveSettings.FG_FLOW_VALUES.indexOf(live.fgFlow).coerceAtLeast(0)) { i ->
            live.fgFlow = LiveSettings.FG_FLOW_VALUES[i]
            apply()
        }.row
        fsrRows += h.switchRow(tr("Auto-HUDLess", "Auto-HUDLess", "Auto-HUDLess", "自动去 HUD"),
            tr("Captures the scene before the first interface pass: a steadier HUD.",
                "Снимок сцены до первого прохода интерфейса: HUD дрожит меньше.",
                "Знімок сцени до першого проходу інтерфейсу: HUD тремтить менше.", "在首个界面通道之前捕获场景：HUD 更稳定。"), live.fsrUiHudless) { on ->
            live.fsrUiHudless = on
            apply()
        }.first
        fsrRows += h.switchRow(tr("Fast motion search", "Быстрый поиск движения", "Швидкий пошук руху", "快速运动搜索"),
            tr("At half the frame's size: less GPU work, shadows and particles a little rougher.",
                "В половину размера кадра: меньше работы видеоядру, тени и частицы чуть грубее.",
                "У половину розміру кадру: менше роботи відеоядру, тіні й частинки трохи грубіші.", "以半帧尺寸搜索：GPU 开销更少，阴影和粒子稍显粗糙。"), live.fsrHalfFlow) { on ->
            live.fsrHalfFlow = on
            MachlatorJni.nativeSetFsr3Options(live.fsrSharpness, live.fsrDeviceFilter, live.fsrHalfFlow)
            h.save()
        }.first
        fsrRows += h.switchRow(tr("Keep the HUD still", "Удерживать HUD на месте", "Утримувати HUD на місці", "保持 HUD 静止"),
            tr("For games without a separate picture of the scene: finds the HUD in the frames so it does not slide with the camera.",
                "Для игр, где нет отдельной картинки без HUD: находит его в кадрах, чтобы он не ездил за камерой.",
                "Для ігор, де немає окремої картинки без HUD: знаходить його в кадрах, щоб він не їздив за камерою.", "适用于没有独立场景画面的游戏：在帧中识别 HUD，使其不会随视角滑动。"),
            live.fsrHudMask) { on ->
            live.fsrHudMask = on
            apply()
        }.first
        paint()
        h.ticks += {
            val c = choice()
            val st = when {
                c == FrameGenChoice.OFF -> tr("Frames between the game's own: smoother motion, one game frame more latency.",
                    "Кадры между кадрами игры: плавнее, но отклик позже на один кадр.",
                    "Кадри між кадрами гри: плавніше, але відгук пізніше на один кадр.", "在游戏自身的帧之间插入补帧：运动更平滑，延迟增加一个游戏帧。")
                c == FrameGenChoice.FSR -> FsrFgHint.text(MachlatorJni.nativeGetFsrFgHint())?.let { "! $it" }
                    ?: MachlatorJni.nativeGetFrameGenStatus()
                else -> MachlatorJni.nativeGetFrameGenStatus()
            }
            main.sub(st.removePrefix("! "), if (st.startsWith("!")) Ui.DANGER else Ui.MUTED)
        }
    }

    /** The game's own frame generation (its "Frame Generation: MetalFX" setting): what makes the generated frame. */
    @Suppress("UNUSED_PARAMETER")
    private fun gameFg(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        lateinit var row: OverlayRow
        fun refresh() {
            val st = MachlatorJni.nativeGetGameFgStatus()
            // ". <engine>: <why>" = the chosen engine made no frame (game_fg_status_text, metal_runtime_mtlfx.inl).
            row.sub(st.ifEmpty { tr("Turned on in the game: Graphics → Frame Generation → MetalFX. Not active now.",
                "Включается в игре: Графика → Генерация кадров → MetalFX. Сейчас не работает.",
                "Вмикається в грі: Графіка → Генерація кадрів → MetalFX. Зараз не працює.", "已开启游戏内设置：图形 → 帧生成 → MetalFX。当前未生效。") },
                if (st.contains(". LSFG:") || st.contains(". FSR 3.1:")) Ui.WARN else Ui.MUTED)
        }
        row = h.selectRow(tr("Game frame generation", "Генерация кадров игры", "Генерація кадрів гри", "游戏帧生成"), "", LiveSettings.GAME_FG_LABELS,
            LiveSettings.gameFgIndex(live.gameFgEngine),
            enabled = { i -> LiveSettings.GAME_FG_CHOICES[i] != LiveSettings.GAME_FG_LSFG || h.facts.frameGenLaunched },
            onDisabled = {
                h.toast(tr("LSFG needs a Lossless.dll chosen in the launcher before the game starts",
                    "Для LSFG нужен Lossless.dll, выбранный в лаунчере до запуска игры",
                    "Для LSFG потрібен Lossless.dll, вибраний у лаунчері до запуску гри", "LSFG 需要在启动游戏前于启动器中选择 Lossless.dll"), long = true)
            }) { i ->
            live.gameFgEngine = LiveSettings.GAME_FG_CHOICES[i]
            MachlatorJni.nativeSetGameFg(live.gameFgEngine)
            h.save()
            refresh()
        }.row
        h.ticks += { refresh() }
    }

    /** The frame limit: one slider, off or 10 to 120 in steps of 5 (user, 2026-12-10; the first page's copy is gone). */
    @Suppress("UNUSED_PARAMETER")
    private fun fpsLimit(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        h.sliderRow(tr("Frame limit", "Лимит кадров", "Ліміт кадрів", "帧率限制"),
            tr("An even pace: less heat and stutter. With frame generation, a little below what the game holds steadily.",
                "Ровный темп: меньше нагрев и рывки. С генерацией кадров ставьте чуть ниже того, что игра держит стабильно.",
                "Рівний темп: менше нагріву й ривків. З генерацією кадрів ставте трохи нижче того, що гра тримає стабільно.", "更平稳的节奏：减少发热和卡顿。开启帧生成时，建议略低于游戏能稳定达到的帧率。"),
            LiveSettings.FPS_SLIDER_OFF, LiveSettings.FPS_LIMIT_MAX, LiveSettings.fpsToSlider(live.fpsLimit), LiveSettings.FPS_STEP,
            { LiveSettings.fpsSliderText(it) },
            onChange = { pos ->
                live.fpsLimit = LiveSettings.fpsFromSlider(pos)
                MachlatorJni.nativeSetFpsLimit(live.fpsLimit)
            },
            onDone = { h.save() })
    }

    /** The screen rate the game is told, next to the limit (user, 2026-12-13: not found in the launcher alone). */
    private fun screenRate(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        h.selectRow(tr("Screen rate for the game", "Частота экрана для игры", "Частота екрана для гри", "游戏识别的屏幕刷新率"),
            tr("What the game takes for its screen's refresh rate. 60 Hz: less heat. With frame generation it is always 60 Hz.",
                "Какую частоту экрана видит игра. 60 Гц: меньше нагрев. С генерацией кадров всегда 60 Гц.",
                "Яку частоту екрана бачить гра. 60 Гц: менше нагріву. З генерацією кадрів завжди 60 Гц.", "游戏认为其屏幕的刷新率。60 Hz：发热更少。开启帧生成时始终为 60 Hz。"),
            LiveSettings.SCREEN_RATE_LABELS, live.screenRate, tag = h.tagOf(item)) { i ->
            live.screenRate = i
            h.save()
        }
    }

    /** The whole screen or the launcher's ratio (user, 2026-12-19: the ratios themselves are the launcher's only). */
    @Suppress("UNUSED_PARAMETER")
    private fun widescreen(h: OverlayHost, item: OverlayItem) {
        val live = h.live
h.switchRow(tr("Full screen", "На весь экран", "На весь екран", "全屏"),
            tr("No black bars. A game that follows its screen's size shows more of the picture; another one is enlarged until it covers the screen.",
                "Без чёрных полос. Игра, которая подстраивается под размер экрана, покажет больше; остальные увеличатся, пока не закроют экран.",
                "Без чорних смуг. Гра, яка підлаштовується під розмір екрана, покаже більше; інші збільшаться, доки не закриють екран.",
                "无黑边。跟随屏幕尺寸的游戏会显示更多画面；其他游戏会被放大直至铺满屏幕。"),
            live.widescreen) { on ->
            live.aspectMode = ScreenShape.forFullScreen(on, h.facts.launchedAspect)
            h.onAspect(live.aspectMode)
            h.save()
            h.rebuild()  // the choice below, and the spatial upscaler's sizes, which follow the new shape
        }
        if (!live.widescreen) return
        h.selectRow(tr("If the game keeps its shape", "Если игра не подстроилась", "Якщо гра не підлаштувалася", "如果游戏保持原有比例"),
            tr("Cut edges: right proportions, but the top and bottom of the picture, with what the game shows there, are lost. Stretch: everything is seen, but wider than it should be.",
                "«Обрезать края»: пропорции верные, но верх и низ картинки вместе с тем, что там показывает игра, не видны. «Растянуть»: видно всё, но картинка шире, чем должна быть.",
                "«Обрізати краї»: пропорції правильні, але верх і низ картинки разом із тим, що там показує гра, не видно. «Розтягнути»: видно все, але картинка ширша, ніж має бути.",
                "裁切边缘：比例正确，但画面上下边缘及游戏显示的内容会丢失。拉伸：画面全部可见，但会比正常比例更宽。"),
            listOf(tr("Cut edges", "Обрезать края", "Обрізати краї", "裁切边缘"), tr("Stretch", "Растянуть", "Розтягнути", "拉伸")),
            if (live.fullScreenStretch) 1 else 0) { i ->
            live.fullScreenStretch = i == 1
            MachlatorJni.nativeSetScreenFill(ScreenShape.fill(live.aspectMode, live.fullScreenStretch))
            h.save()
        }
    }
}

/** Speed and heat: the GPU's clock, Android's hints, latency, the thermal guard, the cores. */
internal object PerformancePage {
    val builders: Map<String, OverlayBuilder> = mapOf(
        "gpu_turbo" to ::gpuTurbo, "adpf" to ::adpf, "latency" to ::latency, "thermal" to ::thermal, "cpu_cores" to ::cpuCores)

    @Suppress("UNUSED_PARAMETER")
    private fun gpuTurbo(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        lateinit var sel: OverlaySelect
        sel = h.selectRow("GPU Turbo", tr("Max clock: the highest clock heat allows. Awake: the GPU never powers down. Both heat more.",
            "«Макс. частота»: самая высокая частота, какую позволяет нагрев. «Не спать»: GPU не выключается. Оба греют сильнее.",
            "«Макс. частота»: найвища частота, яку дозволяє нагрів. «Не спати»: GPU не вимикається. Обидва гріють сильніше.", "最高频率：发热允许范围内的最高频率。常醒：GPU 永不休眠。两者都会增加发热。"),
            LiveSettings.TURBO_LABELS, live.gpuTurbo) { i ->
            if (MachlatorJni.nativeSetGpuTurbo(i)) {
                live.gpuTurbo = i
                h.save()
            } else {
                h.toast(tr("The kernel refused the GPU Turbo request (see the log)", "Ядро отклонило запрос GPU Turbo (см. лог)",
                    "Ядро відхилило запит GPU Turbo (див. лог)", "内核拒绝了 GPU Turbo 请求（详见日志）"))
                // What is in effect after a refusal (gpu_turbo.cpp): a refused "awake" leaves the previous mode, a
                // refused "max clock" leaves the GPU without a request.
                if (i == LiveSettings.TURBO_MAX_CLOCK) {
                    live.gpuTurbo = LiveSettings.TURBO_OFF
                    h.save()
                }
                sel.set(live.gpuTurbo)
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun adpf(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        h.selectRow(tr("Android performance hints", "Подсказки Android (ADPF)", "Підказки Android (ADPF)", "Android 性能提示"),
            tr("Android lowers CPU clocks while the CPU keeps up with the GPU. Eco also asks it to save power.",
                "Android снижает частоты CPU, пока он успевает за GPU. «Эконом» ещё и просит беречь энергию.",
                "Android знижує частоти CPU, поки він встигає за GPU. «Економ» ще й просить берегти енергію.", "CPU 跟得上 GPU 时，Android 会降低 CPU 频率。“节能”还会请求系统省电。"),
            LiveSettings.ADPF_LABELS, live.adpf) { i ->
            live.adpf = i
            MachlatorJni.nativeSetAdpf(i)
            h.save()
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun latency(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        h.switchRow(tr("Low latency", "Низкая задержка", "Низька затримка", "低延迟"),
            tr("A faster response without frame generation; costs about 6 fps when the GPU is the limit.",
                "Отклик быстрее без генерации кадров; стоит около 6 fps, когда упор в GPU.",
                "Відгук швидший без генерації кадрів; коштує близько 6 fps, коли все впирається в GPU.", "未开启帧生成时可获得更快响应；GPU 受限时会损失约 6 fps。"),
            live.lowLatency) { on ->
            live.lowLatency = on
            MachlatorJni.nativeSetLowLatency(on)
            h.save()
        }
        h.switchRow(tr("Unlock the refresh-rate cap", "Снять лок частоты экрана", "Зняти лок частоти екрана", "解除刷新率限制"),
            tr("Frames go to the screen without waiting for its refresh (no vsync, no tearing).",
                "Кадры уходят на экран, не дожидаясь его обновления (без vsync, без разрывов).",
                "Кадри йдуть на екран, не чекаючи його оновлення (без vsync, без розривів).", "帧无需等待屏幕刷新即可输出（无垂直同步，无撕裂）。"),
            live.unlockRefresh) { on ->
            live.unlockRefresh = on
            MachlatorJni.nativeSetPresentUnlocked(on)
            h.save()
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun thermal(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        h.switchRow(tr("Thermal guard", "Тепловая защита", "Тепловий захист", "过热保护"),
            tr("When the phone is about to overheat, the game is held to 30 fps until it cools down a little.",
                "Когда телефон близок к перегреву, игра держится на 30 fps, пока он немного не остынет.",
                "Коли телефон близький до перегріву, гра тримається на 30 fps, доки він трохи не охолоне.", "当手机即将过热时，游戏会被限制在 30 fps，直到温度稍有下降。"),
            live.thermalGuard) { on ->
            live.thermalGuard = on
            // The warm-up run never has the guard (GameActivity starts it the same way).
            MachlatorJni.nativeSetThermalGuard(on && !h.facts.warmupRun)
            h.save()
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun cpuCores(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        lateinit var row: OverlayRow
        fun say(refused: Int) {
            if (refused > 0) row.sub(tr("${live.cpuSummary()}: the system refused some requests ($refused threads, see the log)",
                "${live.cpuSummary()}: система отклонила часть запросов ($refused потоков, см. лог)",
                "${live.cpuSummary()}: система відхилила частину запитів ($refused потоків, див. лог)", "${live.cpuSummary()}：系统拒绝了部分请求（$refused 个线程，详见日志）"), Ui.WARN)
            else row.sub(tr("Available to the game: ${live.cpuSummary()}. Applies at once; the game sizes its thread pools to it at the next start.",
                "Игре доступны: ${live.cpuSummary()}. Действует сразу; число рабочих потоков игра подстроит при следующем запуске.",
                "Грі доступні: ${live.cpuSummary()}. Діє одразу; кількість робочих потоків гра підлаштує під час " +
                "наступного запуску.", "游戏可用核心：${live.cpuSummary()}。立即生效；游戏会在下次启动时按此调整线程池大小。"))
        }
        lateinit var repaint: () -> Unit
        fun apply() {
            val refused = MachlatorJni.nativeSetCpuAffinity(live.effectiveCpuMask())
            h.save()
            say(refused)
        }
        val all = h.ui.ghost(tr("All", "Все", "Усі", "全部"), Ui.ACCENT) {
            live.cpuMask = 0L
            apply()
            repaint()
        }
        row = h.row(tr("CPU cores for the game", "Ядра CPU для игры", "Ядра CPU для гри", "游戏使用的 CPU 核心"), "", all)
        say(0)
        val (grid, rp) = h.ui.chips(LiveSettings.coreLabels(), 4, isOn = { live.coreEnabled(it) }) { i ->
            if (live.toggleCore(i)) apply()
            else h.toast(tr("At least one core must stay on", "Должно остаться хотя бы одно ядро", "Має залишитися хоча б одне ядро", "至少需保留一个核心"))
        }
        repaint = rp
        h.block(grid)
    }
}

/**
 * The game engine's own switches, grouped into presets (GameGraphics): they change on the fly and are remembered.
 * Shown only for the game they were measured in (OverlayModel).
 */
internal object GameGraphicsPage {
    val builders: Map<String, OverlayBuilder> = mapOf("own_gamepad" to ::ownGamepad, "gfx_groups" to ::groups, "population" to ::population)

    /**
     * Path of Exile's own controller support (user, 2026-12-14: in its profile, off by default, switched while the game
     * runs). A version of the game that keeps it elsewhere does not allow it: the switch goes back and says so.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun ownGamepad(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        lateinit var row: OverlayRow
        lateinit var switch: android.widget.Switch
        fun refused() = row.sub(LiveSettings.OWN_GAMEPAD_REFUSED, Ui.WARN)
        val made = h.switchRow(LiveSettings.OWN_GAMEPAD_TITLE, LiveSettings.OWN_GAMEPAD_TEXT, live.ownGamepad) { on ->
            val done = MachlatorJni.nativeSetGameGamepad(on)
            live.ownGamepad = on && done
            h.save()
            h.onPadChanged()
            if (on && !done) {
                switch.isChecked = false
                refused()
            } else if (on) {
                row.sub(LiveSettings.OWN_GAMEPAD_TEXT)
                h.toast(tr("Press any button on the gamepad in the game", "Нажмите в игре любую кнопку геймпада",
                    "Натисніть у грі будь-яку кнопку геймпада", "请在游戏中按一下手柄上的任意按键"))
            }
        }
        row = made.first
        switch = made.second
        // Saved as on, and this copy of the game did not allow it at its start (an update of the game).
        if (live.ownGamepad && !MachlatorJni.nativeGameReadsControllers()) refused()
    }

    @Suppress("UNUSED_PARAMETER")
    private fun groups(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        for (g in GameGraphics.groupsFor(h.facts.profileId)) {
            lateinit var row: OverlayRow
            row = h.selectRow(g.title, g.levels[live.gfxLevel(g)].hint,
                // The presets are stored by their names in capitals ("OFF", "ULTRA"); on screen they read like every other label.
                g.levels.map { OverlayModel.sentenceCase(it.label) }, live.gfxLevel(g)) { i ->
                live.setGfxLevel(g, i)
                h.save()
                val level = live.gfxLevel(g)
                val missing = GameGraphics.apply(g, level)
                val lv = g.levels[level]
                when {
                    missing < 0 -> row.sub(tr("${lv.hint}. Applies once the game has loaded.", "${lv.hint}. Применится, когда игра загрузится.",
                        "${lv.hint}. Застосується, коли гра завантажиться.", "${lv.hint}。游戏加载完成后生效。"))
                    missing > 0 -> row.sub(tr("${lv.hint}. The game did not let $missing variable(s) change (see the log).",
                        "${lv.hint}. $missing перем. игра не дала изменить (см. лог).",
                        "${lv.hint}. $missing змін. гра не дала змінити (див. лог).", "${lv.hint}。游戏不允许修改 $missing 个变量（详见日志）。"), Ui.DANGER)
                    else -> row.sub(lv.hint)
                }
            }.row
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun population(h: OverlayHost, item: OverlayItem) {
        val live = h.live
        h.sliderRow(tr("Crowds and traffic", "Толпа и транспорт", "Натовп і транспорт", "人群与车流"),
            tr("Affects people and cars that spawn anew. 100 %: as the game set it.",
                "Действует на тех, кто появляется заново. 100 % — как задала игра.",
                "Діє на тих, хто з'являється заново. 100 % — як задала гра.", "影响新刷出的行人和车辆。100%：保持游戏默认设置。"),
            0, 100, live.population, 5, { if (it == 0) tr("off", "выкл", "вимк", "关") else "$it %" },
            onChange = { v -> live.population = v },
            onDone = {
                h.save()
                GameGraphics.applyPopulation(live.population)
            })
    }
}
