package com.K1rAQu.Machlator

/**
 * Mesa Turnip TU_DEBUG flags. Names are taken verbatim from tu_debug_options[] in
 * mesa/src/freedreno/vulkan/tu_util.cc (Mesa main, fetched 2026-11-24). Turnip parses the variable with
 * parse_debug_string(), so names an older Turnip build does not know are ignored. Proprietary Qualcomm
 * drivers ignore TU_DEBUG entirely.
 *
 * Descriptions are short paraphrases of what the flag name controls; see Mesa's freedreno docs for details.
 * Each is given in English, Russian and Simplified Chinese; [Flag.hint] / [Group.title] follow the interface
 * language (L10n).
 */
object TuDebugFlags {
    data class Flag(val name: String, private val en: String, private val ru: String = en, private val zh: String = "") {
        val hint: String get() = tr(en, ru, en, zh.ifEmpty { en })
    }

    data class Group(private val en: String, private val ru: String, val flags: List<Flag>, private val zh: String = "") {
        val title: String get() = tr(en, ru, en, zh.ifEmpty { en })
    }

    val GROUPS = listOf(
        Group(
            "Rendering / compatibility", "Рендер / совместимость",
            listOf(
                Flag("sysmem", "Force rendering to system memory (no tiled GMEM)",
                    "Принудительный рендер в системную память (без тайлового GMEM)",
                    "强制将渲染输出到系统内存（不使用分块 GMEM）"),
                Flag("gmem", "Force tiled rendering through GMEM", "Принудительный тайловый рендер через GMEM",
                    "强制通过 GMEM 进行分块渲染"),
                Flag("nobin", "Disable the binning pass", "Отключить binning-проход", "禁用分箱（binning）阶段"),
                Flag("forcebin", "Force the binning pass", "Принудительный binning-проход", "强制启用分箱（binning）阶段"),
                Flag("nobinmerging", "Do not merge bins", "Не объединять бины", "不合并 bin"),
                Flag("nocb", "Disable concurrent binning", "Отключить concurrent binning", "禁用并发分箱（concurrent binning）"),
                Flag("forcecb", "Force concurrent binning", "Принудительный concurrent binning",
                    "强制启用并发分箱（concurrent binning）"),
                Flag("noubwc", "Disable UBWC image compression", "Отключить UBWC-сжатие изображений", "禁用 UBWC 图像压缩"),
                Flag("nolrz", "Disable LRZ (early Z test)", "Отключить LRZ (ранний Z-тест)", "禁用 LRZ（提前 Z 测试）"),
                Flag("nolrzfc", "Disable LRZ fast clear", "Отключить fast-clear для LRZ", "禁用 LRZ 快速清除（fast clear）"),
                Flag("nomultipos", "Disable multi-position output", "Отключить multi-position вывод", "禁用多位置（multi-position）输出"),
                Flag("nofdm", "Disable the fragment density map", "Отключить fragment density map", "禁用片元密度图（fragment density map）"),
                Flag("noconcurrentresolves", "Disable concurrent resolves", "Отключить параллельные resolve", "禁用并发 resolve"),
                Flag("noconcurrentunresolves", "Disable concurrent unresolves", "Отключить параллельные unresolve", "禁用并发 unresolve"),
                Flag("3d_load", "Load attachments through the 3D path", "Загрузка вложений через 3D-путь", "通过 3D 路径加载附件（attachments）"),
                Flag("unaligned_store", "Unaligned store mode", "Режим unaligned store", "非对齐存储模式"),
                Flag("rast_order", "Enable rasterization-order access", "Включить rasterization order доступ", "启用光栅化顺序（rasterization order）访问"),
                Flag("push_consts_per_stage", "Push constants per shader stage",
                    "Push-константы отдельно для каждой стадии", "按着色器阶段分别推送 push 常量"),
                Flag("dynamic", "Force dynamic state", "Принудительно динамическое состояние", "强制使用动态状态"),
                Flag("hiprio", "High GPU queue priority", "Высокий приоритет GPU-очереди", "高 GPU 队列优先级"),
                Flag("computeroundrobin", "Round-robin for compute", "Round-robin для compute", "计算任务使用轮询调度（round-robin）"),
                Flag("gmem_warmup", "GMEM warm-up", "GMEM warmup", "GMEM 预热"),
                Flag("fdm", "Fragment density map (debugging)", "Fragment density map (отладка)", "片元密度图（调试）"),
                Flag("fdmoffset", "Fragment density map offset (debugging)", "Fragment density map offset (отладка)", "片元密度图偏移（调试）"),
            ),
            zh = "渲染 / 兼容性",
        ),
        Group(
            "Crash hunting (slow)", "Поиск падений (медленно)",
            listOf(
                Flag("flushall", "Flush caches after every command", "Сбрасывать кэши после каждой команды", "每条命令后刷新缓存"),
                Flag("syncdraw", "Wait for the GPU after every draw", "Ждать GPU после каждого draw", "每次绘制后等待 GPU"),
                Flag("check_cmd_buffer_status", "Check command buffer status", "Проверять статус командных буферов", "检查命令缓冲区状态"),
            ),
            zh = "崩溃排查（较慢）",
        ),
        Group(
            "Logs and dumps", "Логи и дампы",
            listOf(
                Flag("startup", "Driver initialisation log", "Лог инициализации драйвера", "驱动初始化日志"),
                Flag("perf", "Performance warnings", "Предупреждения о производительности", "性能警告"),
                Flag("perfc", "Performance counters", "Счётчики производительности", "性能计数器"),
                Flag("perfcraw", "Raw performance counters", "Сырые счётчики производительности", "原始性能计数器"),
                Flag("nir", "Dump shader NIR", "Дамп NIR шейдеров", "转储着色器 NIR"),
                Flag("dumpas", "Dump shader assembly", "Дамп ассемблера шейдеров", "转储着色器汇编"),
                Flag("layout", "Image layout log", "Лог раскладки изображений", "图像布局日志"),
                Flag("bos", "Buffer object log", "Лог буферных объектов", "缓冲区对象日志"),
                Flag("log_skip_gmem_ops", "Log skipped GMEM operations", "Лог пропущенных GMEM-операций", "记录被跳过的 GMEM 操作"),
                Flag("rd", "Dump the command stream (RD)", "Дамп командного потока (RD)", "转储命令流（RD）"),
                Flag("comm", "comm debugging", "Отладка comm", "comm 调试"),
            ),
            zh = "日志与转储",
        ),
        // No longer in Mesa main's tu_debug_options[]: only Turnip builds on an older Mesa base / forks read them.
        Group(
            "Old Turnip builds", "Старые сборки Turnip",
            listOf(
                Flag("noconform", "Expose features that did not pass conformance (old builds)",
                    "Открывать возможности, не прошедшие conformance (старые сборки)", "公开未通过一致性测试的功能（旧版构建）"),
                Flag("deck_emu", "Steam Deck emulation (old builds)", "Эмуляция Steam Deck (старые сборки)", "Steam Deck 模拟（旧版构建）"),
            ),
            zh = "旧版 Turnip 构建",
        ),
    )

    val ALL: List<Flag> = GROUPS.flatMap { it.flags }

    /**
     * TU_AUTOTUNE_ALGO values (tu_autotune::get_env_config in src/freedreno/vulkan/tu_autotune.cc): how Turnip picks
     * sysmem vs GMEM (tiled) rendering per render pass. "" = unset (driver default = bandwidth). Older Turnip builds
     * without the variable ignore it; unknown values make Turnip warn and keep its default.
     */
    val AUTOTUNE_ALGOS: List<Flag> = listOf(
        Flag("", "Driver default (bandwidth)", "По умолчанию драйвера (bandwidth)", "驱动默认（按带宽）"),
        Flag("bandwidth", "Estimate memory traffic from the number of draws and attachments",
            "Оценка трафика памяти по числу draw и вложений", "根据绘制调用和附件数量估算内存流量"),
        Flag("profiled", "Time every pass on the GPU in both modes and pick the faster",
            "Замер времени GPU каждого пасса в обоих режимах, выбор быстрого",
            "在两种模式下测量每个渲染通道的 GPU 耗时，并选择更快的"),
        Flag("profiled_imm", "Like profiled, but decide right after measuring",
            "Как profiled, но решение принимается сразу после замера", "类似 profiled，但测量后立即决定"),
        Flag("prefer_sysmem", "Always sysmem until GMEM is clearly faster",
            "Всегда sysmem, пока GMEM не окажется явно быстрее", "始终使用 sysmem，除非 GMEM 明显更快"),
        Flag("prefer_gmem", "Always GMEM until sysmem is clearly faster",
            "Всегда GMEM, пока sysmem не окажется явно быстрее", "始终使用 GMEM，除非 sysmem 明显更快"),
    )

    fun autotuneLabel(value: String): String =
        AUTOTUNE_ALGOS.firstOrNull { it.name == value }?.let { if (it.name.isEmpty()) "default" else it.name } ?: value

    /**
     * IR3_SHADER_DEBUG values (shader_debug_options in src/freedreno/ir3/ir3_compiler.c) worth an A/B test. Unknown
     * names are ignored by Mesa. A non-empty value makes the runtime use its own pipeline cache file (cold compile on
     * the first launch), so binaries built without the flag are not reused. 0.5.26 also had "spillall": one frame took
     * 1.2 s with it (RE Village did not get to its menu), so it tested nothing; a saved one is dropped at the load.
     */
    val IR3_DEBUG_OPTIONS: List<Flag> = listOf(
        Flag("", "Not set (normal compilation)", "Не задано (обычная компиляция)", "未设置（正常编译）"),
        Flag("nopreamble", "No preamble: uniform loads stay in the shader body (tests the cost of a draw)",
            "Без preamble: uniform-загрузки остаются в теле шейдера (тест стоимости draw)", "无 preamble：uniform 加载保留在着色器主体中（测试单次绘制的开销）"),
        Flag("noearlypreamble", "Late preamble only, no early one", "Preamble только поздний, без раннего", "仅使用晚期 preamble，不使用早期 preamble"),
        // BioSensor MK-V (a Turnip on which RE Village's new game is said not to crash) carries an
        // alias_tex_no_gpr_reuse quirk that no other Turnip build has; this is Mesa's own way to keep alias.tex out.
        // PS_Forward (RE Village's suspect): 472 alias.tex -> 0, 8679 -> 8505 instructions, no spills (PC check).
        Flag("noaliastex", "No alias.tex: texture coordinates set up without register aliases (tests a GPU lost in big pixel shaders on Adreno 8xx)",
            "Без alias.tex: координаты текстур без псевдонимов регистров (тест потери GPU в больших пиксельных шейдерах на Adreno 8xx)", "无 alias.tex：纹理坐标不使用寄存器别名（用于测试 Adreno 8xx 大型像素着色器中丢失 GPU 的问题）"),
        Flag("nodescprefetch", "No descriptor prefetch in the preamble", "Без предвыборки дескрипторов в preamble", "preamble 中不预取描述符"),
        Flag("fullsync", "Wait after every memory and texture read (slower; tests a GPU that is lost at random)",
            "Ждать после каждого чтения памяти и текстур (медленнее; тест при случайной потере GPU)", "每次内存和纹理读取后都等待（较慢；用于测试随机丢失 GPU 的问题）"),
        Flag("fullnop", "Pauses before every instruction (much slower; the same test, for the order of instructions)",
            "Паузы перед каждой инструкцией (намного медленнее; тот же тест, порядок инструкций)", "每条指令前暂停（慢得多；同样的测试，用于排查指令顺序问题）"),
    )

    fun ir3DebugLabel(value: String): String =
        IR3_DEBUG_OPTIONS.firstOrNull { it.name == value }
            ?.let { if (it.name.isEmpty()) tr("not set", "не задано", "не задано", "未设置") else it.name } ?: value

    fun parse(value: String): Set<String> =
        value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Joins checked flags (table order) and free-form extra flags into the TU_DEBUG value. */
    fun join(checked: Set<String>, extra: String): String {
        val known = ALL.map { it.name }.filter { it in checked }
        val extras = parse(extra).filter { it !in known }
        return (known + extras).joinToString(",")
    }
}