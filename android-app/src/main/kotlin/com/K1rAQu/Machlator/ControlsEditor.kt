package com.K1rAQu.Machlator

import android.app.Activity
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * The editor of an on-screen layout (GameActivity.startLayoutEditor), drawn over the running game.
 *
 * A bar at the top or bottom: add a control, undo and redo, snapping, the game's layouts, done; with a control
 * selected, a second row: its properties, duplicate, delete, size, and lining it up (middle of the screen, the
 * mirrored place). A card at the side of the screen (opposite the selected control) holds one of:
 *  - the palette: every kind of control with a picture of it, in groups;
 *  - the properties of the selected control: what it sends, how it is pressed (hold, tap on / tap off, turbo), aiming
 *    with the same finger, the shift-layer alternative, a macro's steps, a stick's dead zone, response and run edge,
 *    its name, shape, colour, opacity, size and when it is shown;
 *  - the game's layouts: switch, new from a template, rename, reset, delete, export and import.
 * Moving and resizing happen on the controls view itself (ControlsView); every change lands in the profile's
 * elements, can be undone, and GameActivity saves the profiles when the editor closes.
 */
class ControlsEditor(private val activity: Activity, private val onDone: () -> Unit) {
    private val ui = UiKit(activity)
    private var view: ControlsView? = null
    private var profiles: ControlProfiles? = null
    private val profile: ControlProfile? get() = profiles?.selected
    private val history = EditHistory()
    private var atTop = true

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * activity.resources.displayMetrics.density

    private val title = TextView(activity).apply {
        setTextColor(Ui.TEXT)
        textSize = 15f
        typeface = Ui.BOLD
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val info = TextView(activity).apply {
        setTextColor(Ui.MUTED)
        textSize = 12.5f
        typeface = Ui.REGULAR
        maxLines = 2
        setPadding(0, dp(2), 0, 0)
    }
    private var undoBtn: Button
    private var redoBtn: Button
    private var snapBtn: Button
    private var selectionRow: LinearLayout

    private fun compact(b: Button): Button = b.apply { setPadding(dp(8), dp(9), dp(8), dp(9)) }

    private fun buttonRow(buttons: List<Pair<View, Float>>): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(8), 0, 0)
        buttons.forEachIndexed { i, (b, weight) ->
            addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                if (i > 0) leftMargin = dp(6)
            })
        }
    }

    private val bar: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = RoundDrawable(Ui.alpha(Ui.BG, 0xF2), Ui.LINE, dpf(1f), dpf(20f))
        setPadding(dp(16), dp(12), dp(16), dp(12))
        isClickable = true  // touches on the bar never reach the controls underneath
        addView(title)
        addView(info)
        undoBtn = compact(ui.ghost(tr("Undo", "Отменить", "Скасувати", "撤销"), Ui.TEXT) { undo() })
        redoBtn = compact(ui.ghost(tr("Redo", "Вернуть", "Повернути", "重做"), Ui.TEXT) { redo() })
        snapBtn = compact(ui.ghost("", Ui.TEXT) { toggleSnap() })
        addView(buttonRow(listOf(
            compact(ui.ghost(tr("Add", "Добавить", "Додати", "添加"), Ui.ACCENT) { openAdd() }) to 1.2f,
            undoBtn to 1.1f, redoBtn to 1.1f, snapBtn to 1.3f,
            compact(ui.ghost(tr("Layouts", "Раскладки", "Розкладки", "布局"), Ui.TEXT) { openLayouts() }) to 1.2f,
            compact(ui.ghost("⇅", Ui.MUTED) { flip() }) to 0.5f,
            ui.primary(tr("Done", "Готово", "Готово", "完成")) { onDone() }.apply {
                textSize = 13.5f
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(8), dp(10), dp(8), dp(10))
            } to 1.1f,
        )))
        selectionRow = buttonRow(listOf(
            compact(ui.ghost(tr("Properties", "Свойства", "Властивості", "属性"), Ui.ACCENT) { view?.selected?.let { openEdit(it.el) } }) to 1.4f,
            compact(ui.ghost(tr("Copy", "Копия", "Копія", "复制"), Ui.TEXT) { view?.selected?.let { duplicate(it.el) } }) to 1f,
            compact(ui.ghost(tr("Delete", "Удалить", "Видалити", "删除"), Ui.DANGER) { view?.selected?.let { delete(it.el) } }) to 1.1f,
            compact(ui.ghost("−", Ui.TEXT) { view?.scaleSelected(1f / 1.08f) }) to 0.5f,
            compact(ui.ghost("+", Ui.TEXT) { view?.scaleSelected(1.08f) }) to 0.5f,
            compact(ui.ghost(tr("Centre ↔", "Центр ↔", "Центр ↔", "水平居中"), Ui.TEXT) { view?.alignSelected(ControlsView.Align.CENTER_X) }) to 1.1f,
            compact(ui.ghost(tr("Centre ↕", "Центр ↕", "Центр ↕", "垂直居中"), Ui.TEXT) { view?.alignSelected(ControlsView.Align.CENTER_Y) }) to 1.1f,
            compact(ui.ghost(tr("Mirror", "Зеркало", "Дзеркало", "镜像"), Ui.TEXT) { view?.alignSelected(ControlsView.Align.MIRROR) }) to 1.1f,
        ))
        addView(selectionRow)
    }

    private val cardContent = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(20))
    }
    private val card = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false
        setBackgroundColor(Ui.alpha(Ui.BG, 0xF4))
        isClickable = true
        visibility = View.GONE
        addView(cardContent)
    }
    /** The control whose card is open (null: no card, the palette or the layouts). */
    private var cardElement: ControlElement? = null

    /** Over the whole screen; only the bar and the card take touches, the rest goes to the controls underneath. */
    val root: FrameLayout = FrameLayout(activity).apply {
        visibility = View.GONE
        addView(bar, barParams())
        addView(card, cardParams(Gravity.END))
    }

    val isShown: Boolean get() = root.visibility == View.VISIBLE

    /**
     * The width of the screen lying on its side, whichever way it stands now: the game screen builds this editor while
     * the start's picture may still stand upright (it turns when the game has a frame), and the editor is used only
     * on its side.
     */
    private fun longSidePx(): Int = activity.resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }

    private fun barParams(): FrameLayout.LayoutParams {
        val screenW = longSidePx()
        return FrameLayout.LayoutParams(minOf(dp(860), (screenW * 0.94f).toInt()), FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL or if (atTop) Gravity.TOP else Gravity.BOTTOM).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        }
    }

    private fun cardParams(side: Int): FrameLayout.LayoutParams {
        val screenW = longSidePx()
        return FrameLayout.LayoutParams(minOf(dp(400), (screenW * 0.46f).toInt()).coerceAtLeast(dp(260)),
            FrameLayout.LayoutParams.MATCH_PARENT, side)
    }

    private fun flip() {
        atTop = !atTop
        bar.layoutParams = barParams()
    }

    // ---------------------------------------------------------------- undo / redo

    /** Before a change: the state it replaces goes to the undo list. Changes with the same [key] in a row are one step. */
    private fun mark(key: String? = null) {
        val p = profile ?: return
        history.mark(p.elementsText(), key, SystemClock.uptimeMillis())
        paintHistory()
    }

    private fun paintHistory() {
        for ((b, on) in listOf(undoBtn to history.canUndo, redoBtn to history.canRedo)) {
            b.isEnabled = on
            b.alpha = if (on) 1f else 0.4f
        }
    }

    private fun restore(state: String?) {
        val p = profile ?: return
        if (state == null || !p.restoreElements(state)) {
            paintHistory()
            return
        }
        // The controls are new objects now: the selection and an open card find theirs again by id. (The rebuild
        // drops the selection, which closes the card of a control: it is opened again below.)
        val selectedId = view?.selected?.el?.id
        val cardId = if (card.visibility == View.VISIBLE) cardElement?.id else null
        val scrollY = card.scrollY
        view?.rebuild()
        val again = p.elements.firstOrNull { it.id == selectedId }
        view?.selectElement(again)
        val el = p.elements.firstOrNull { it.id == cardId }
        if (cardId != null && el != null) {
            if (cardElement !== el) openEdit(el)
            card.post { card.scrollTo(0, scrollY) }
        }
        paintHistory()
    }

    private fun undo() {
        val p = profile ?: return
        restore(history.undo(p.elementsText()))
    }

    private fun redo() {
        val p = profile ?: return
        restore(history.redo(p.elementsText()))
    }

    private fun toggleSnap() {
        val v = view ?: return
        v.snap = !v.snap
        paintSnap()
    }

    private fun paintSnap() {
        val on = view?.snap ?: true
        snapBtn.text = if (on) tr("Snap: on", "Сетка: вкл", "Сітка: увімк", "吸附：开") else tr("Snap: off", "Сетка: выкл", "Сітка: вимк", "吸附：关")
        snapBtn.setTextColor(if (on) Ui.ACCENT else Ui.MUTED)
    }

    // ---------------------------------------------------------------- bar

    private fun kindName(el: ControlElement): String = when {
        el.bind == ControlElement.Bind.KEYBOARD -> tr("Keyboard button", "Кнопка клавиатуры", "Кнопка клавіатури", "键盘按键")
        el.bind == ControlElement.Bind.SETTINGS -> tr("Settings button", "Кнопка настроек", "Кнопка налаштувань", "设置按钮")
        el.bind == ControlElement.Bind.HIDE_CONTROLS -> tr("Hide the controls", "Скрыть управление", "Сховати керування", "隐藏控件")
        el.bind == ControlElement.Bind.SWITCH_LAYOUT -> tr("Next layout", "Следующая раскладка", "Наступна розкладка", "下一个布局")
        el.bind == ControlElement.Bind.POINTER_MODE -> tr("Touch / mouse", "Тач / мышь", "Тач / миша", "触摸 / 鼠标")
        el.kind == ControlElement.Kind.TOUCHPAD -> tr("Touch camera", "Тач-камера", "Тач-камера", "触摸视角")
        el.kind == ControlElement.Kind.WHEEL -> tr("Radial menu", "Радиальное меню", "Радіальне меню", "轮盘菜单")
        el.kind == ControlElement.Kind.DPAD -> tr("D-pad", "Крестовина", "Хрестовина", "方向键")
        el.kind == ControlElement.Kind.STICK -> if (el.floating) tr("Floating stick", "Плавающий стик", "Плаваючий стік", "浮动摇杆") else tr("Stick", "Стик", "Стік", "摇杆")
        el.bind == ControlElement.Bind.MACRO -> if (el.chord) tr("Chord", "Сочетание", "Комбінація", "组合键") else tr("Macro", "Макрос", "Макрос", "宏")
        el.bind == ControlElement.Bind.LAYER -> tr("Shift layer", "Слой (модификатор)", "Шар (модифікатор)", "Shift 层")
        el.aim -> tr("Fire and aim", "Огонь с прицелом", "Вогонь із прицілом", "开火并瞄准")
        el.press == ControlElement.Press.TOGGLE -> tr("Toggle button", "Тогл-кнопка", "Тогл-кнопка", "切换按钮")
        el.press == ControlElement.Press.TURBO -> tr("Turbo button", "Турбо-кнопка", "Турбо-кнопка", "连发按钮")
        else -> tr("Button", "Кнопка", "Кнопка", "按钮")
    }

    private fun describe(el: ControlElement): String {
        val what = when (el.bind) {
            ControlElement.Bind.KEY -> tr("key ", "клавиша ", "клавіша ", "按键 ") + MacKeys.name(el.codes.firstOrNull() ?: -1)
            ControlElement.Bind.MOUSE_BUTTON -> tr("mouse ", "мышь ", "миша ", "鼠标 ") + ControlTemplates.mouseButtonName(el.codes.firstOrNull() ?: 0)
            ControlElement.Bind.PAD_BUTTON -> tr("gamepad ", "геймпад ", "геймпад ", "手柄 ") + PadButtons.name(el.codes.firstOrNull() ?: -1)
            ControlElement.Bind.PAD_DPAD -> tr("d-pad of the gamepad", "крестовина геймпада", "хрестовина геймпада", "手柄方向键")
            ControlElement.Bind.PAD_STICK_LEFT -> tr("left stick of the gamepad", "левый стик геймпада", "лівий стік геймпада", "手柄左摇杆")
            ControlElement.Bind.PAD_STICK_RIGHT -> tr("right stick of the gamepad", "правый стик геймпада", "правий стік геймпада", "手柄右摇杆")
            ControlElement.Bind.KEYS_STICK -> tr("keys ", "клавиши ", "клавіші ", "按键 ") + ControlTemplates.autoLabel(el.bind, el.codes)
            ControlElement.Bind.MOUSE_STICK -> tr("mouse movement", "движение мыши", "рух миші", "鼠标移动")
            ControlElement.Bind.MACRO, ControlElement.Bind.RADIAL -> el.steps.joinToString(if (el.chord) " + " else ", ") { it.name }
            else -> ControlTemplates.autoLabel(el.bind, el.codes)
        }
        val kind = kindName(el)
        val name = el.label.ifEmpty { ControlTemplates.autoLabel(el.bind, el.codes) }
        val head = if (name.isEmpty() || what.endsWith(name)) kind else "$kind «$name»"
        return if (what.isEmpty()) head else "$head — $what"
    }

    private fun showSelection(item: ControlsEngine.Item?) {
        val el = item?.el
        info.text = if (el == null) {
            tr("Tap a control to select it and drag it; tap it again for its properties. The corner handle or a pinch resizes.",
                "Коснитесь элемента, чтобы выбрать и перетащить; ещё раз — свойства. Размер — ручка в углу или щипок.",
                "Торкніться елемента, щоб вибрати й перетягнути; ще раз — властивості. Розмір — ручка в кутку або щипок.", "点击控件即可选中并拖动；再次点击可查看其属性。拖动角上的手柄或双指捏合可缩放。")
        } else {
            "${describe(el)} · ${(el.hw * 2).roundToInt()}×${(el.hh * 2).roundToInt()}"
        }
        // The bar stays low over the picture: with a control selected its line replaces the layout's name.
        info.maxLines = if (el == null) 2 else 1
        info.ellipsize = android.text.TextUtils.TruncateAt.END
        title.visibility = if (el == null) View.VISIBLE else View.GONE
        selectionRow.visibility = if (el != null) View.VISIBLE else View.GONE
        (selectionRow.getChildAt(2) as? Button)?.let { del ->
            val can = el != null && !el.isFixed
            del.isEnabled = can
            del.alpha = if (can) 1f else 0.4f
        }
        // An open card follows the selection: another control → its card; nothing selected → no card.
        if (card.visibility == View.VISIBLE && cardElement != null && cardElement !== el) {
            if (el != null) openEdit(el) else closeCard()
        }
    }

    // ---------------------------------------------------------------- card

    private fun openCard(side: Int) {
        card.layoutParams = cardParams(side)
        card.visibility = View.VISIBLE
        bar.visibility = View.GONE
    }

    private fun closeCard() {
        cardElement = null
        card.visibility = View.GONE
        bar.visibility = View.VISIBLE
        hideKeyboard()
        showSelection(view?.selected)
    }

    private fun hideKeyboard() {
        val imm = activity.getSystemService(Activity.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun roundButton(text: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Ui.MUTED)
        textSize = 17f
        gravity = Gravity.CENTER
        background = RoundDrawable(Ui.SURFACE_HI, 0, 0f, dpf(18f))
        setOnClickListener { onClick() }
    }

    /** The card's title with a close button; [onBack]: a page inside the card, with a way back to the page before. */
    private fun cardTitle(text: String, onBack: (() -> Unit)? = null): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (onBack != null) {
            addView(roundButton("‹") { onBack() }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(10) })
        }
        addView(TextView(activity).apply {
            this.text = text
            setTextColor(Ui.TEXT)
            textSize = 20f
            typeface = Ui.BOLD
            maxLines = 2
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // The bar is under the card while it is open: undo and redo are here as well.
        addView(roundButton("↶") { undo() }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(6) })
        addView(roundButton("↷") { redo() }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(6) })
        addView(roundButton("✕") { closeCard() }, LinearLayout.LayoutParams(dp(36), dp(36)))
    }

    private fun section(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Ui.TEXT)
        textSize = 14.5f
        typeface = Ui.BOLD
        setPadding(0, dp(18), 0, 0)
    }

    private fun onText(edit: EditText, onChange: (String) -> Unit) {
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { onChange(s?.toString() ?: "") }
        })
    }

    // ---- the palette ----

    private class Kind(val name: String, val make: () -> ControlElement)

    private fun addElement(make: () -> ControlElement) {
        val p = profile ?: return
        mark()
        val el = make().apply {
            id = p.newElementId()
            ax = 0.5f
            ay = 0.5f
            dx = 0f
            dy = 0f
            // New controls are on screen in gameplay and in menus alike ("when it is shown" narrows that); only a
            // camera area keeps to gameplay, where the game holds the cursor: in menus the finger is the cursor.
            mode = if (kind == ControlElement.Kind.TOUCHPAD && p.type == ControlProfile.Type.KBM) ControlElement.Mode.GAME else ControlElement.Mode.BOTH
            if (label.isEmpty() && kind != ControlElement.Kind.DPAD && !isService) label = ControlTemplates.autoLabel(bind, codes)
        }
        p.elements += el
        view?.rebuild()
        view?.selectElement(el)
        openEdit(el)
    }

    private fun tile(k: Kind): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), RoundDrawable(Ui.ACCENT_SOFT, Ui.ACCENT, dpf(1f), dpf(14f)))
            addState(intArrayOf(), RoundDrawable(Ui.SURFACE, Ui.LINE, dpf(1f), dpf(14f)))
        }
        setPadding(dp(4), dp(6), dp(4), dp(8))
        addView(ControlPreviewView(activity, k.make()), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(58)))
        addView(TextView(activity).apply {
            text = k.name
            setTextColor(Ui.TEXT)
            textSize = 11.5f
            typeface = Ui.MEDIUM
            gravity = Gravity.CENTER
            maxLines = 2
            minLines = 2
        })
        isClickable = true
        setOnClickListener { addElement(k.make) }
    }

    private fun openAdd() {
        cardElement = null
        val c = cardContent
        c.removeAllViews()
        c.addView(cardTitle(tr("New control", "Новый элемент", "Новий елемент", "新建控件")))
        c.addView(ui.body(tr("It appears in the middle of the screen: drag it into place, then set it up.",
            "Появится в центре экрана: перетащите на место и настройте.",
            "З'явиться в центрі екрана: перетягніть на місце й налаштуйте.", "它会出现在屏幕中央：先拖到合适位置，再进行设置。"), Ui.MUTED, 12.5f))
        val B = ControlElement.Kind.BUTTON
        val S = ControlElement.Kind.STICK
        val kbm = profile?.type == ControlProfile.Type.KBM
        fun button(bind: ControlElement.Bind, code: Int, label: String = "") =
            ControlElement("", B, bind, intArrayOf(code), hw = 6f, hh = 6f, label = label)
        fun group(name: String, kinds: List<Kind>) {
            c.addView(section(name))
            for (three in kinds.chunked(3)) {
                c.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(8), 0, 0)
                    for (i in 0 until 3) {
                        val v = three.getOrNull(i)?.let { tile(it) } ?: View(activity)
                        addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(6) })
                    }
                })
            }
        }
        val keys = listOf(
            Kind(tr("Key", "Клавиша", "Клавіша", "按键")) { button(ControlElement.Bind.KEY, MacKeys.SPACE) },
            Kind(tr("Mouse button", "Кнопка мыши", "Кнопка миші", "鼠标按键")) { button(ControlElement.Bind.MOUSE_BUTTON, 0) },
            Kind(tr("Wheel up", "Колесо вверх", "Колесо вгору", "滚轮向上")) { ControlElement("", B, ControlElement.Bind.WHEEL_UP, hw = 5f, hh = 5f) },
            Kind(tr("Wheel down", "Колесо вниз", "Колесо вниз", "滚轮向下")) { ControlElement("", B, ControlElement.Bind.WHEEL_DOWN, hw = 5f, hh = 5f) },
        )
        val padButtons = listOf(
            Kind(tr("Gamepad button", "Кнопка геймпада", "Кнопка геймпада", "手柄按键")) { button(ControlElement.Bind.PAD_BUTTON, PadButtons.A) },
            Kind(tr("Trigger", "Курок", "Курок", "扳机键")) {
                ControlTemplates.pad("", PadButtons.RT, 0.5f, 0.5f, 0f, 0f, 7.2f, 4.4f, ControlElement.Shape.ROUNDED)
            },
        )
        group(tr("Buttons", "Кнопки", "Кнопки", "按键"), if (kbm) keys + padButtons else padButtons + keys)
        group(tr("Ways to press", "Способы нажатия", "Способи натискання", "按下方式"), listOf(
            Kind(tr("Toggle: tap on, tap off", "Тогл: вкл / выкл", "Тогл: увімк / вимк", "切换：点一下开，再点一下关")) {
                (if (kbm) button(ControlElement.Bind.KEY, MacKeys.SHIFT, tr("Run", "Бег", "Біг", "奔跑")) else button(ControlElement.Bind.PAD_BUTTON, PadButtons.L3))
                    .apply { press = ControlElement.Press.TOGGLE }
            },
            Kind(tr("Turbo: repeats while held", "Турбо: автоповтор", "Турбо: автоповтор", "连发：按住时连续触发")) {
                (if (kbm) button(ControlElement.Bind.MOUSE_BUTTON, 0) else button(ControlElement.Bind.PAD_BUTTON, PadButtons.X))
                    .apply { press = ControlElement.Press.TURBO }
            },
            Kind(tr("Shift layer", "Слой (модификатор)", "Шар (модифікатор)", "Shift 层")) { button(ControlElement.Bind.LAYER, 0) },
            Kind(tr("Macro: one after another", "Макрос: по очереди", "Макрос: по черзі", "宏：依次执行")) {
                button(ControlElement.Bind.MACRO, 0).apply {
                    if (kbm) { steps += ControlAction.key(MacKeys.Q); steps += ControlAction.key(MacKeys.E) }
                    else { steps += ControlAction.pad(PadButtons.B); steps += ControlAction.pad(PadButtons.A) }
                }
            },
            Kind(tr("Chord: all together", "Сочетание: вместе", "Комбінація: разом", "组合键：同时按下")) {
                button(ControlElement.Bind.MACRO, 0).apply {
                    chord = true
                    if (kbm) { steps += ControlAction.key(MacKeys.SHIFT); steps += ControlAction.key(MacKeys.W) }
                    else { steps += ControlAction.pad(PadButtons.LB); steps += ControlAction.pad(PadButtons.RB) }
                    label = steps.joinToString("+") { it.name }
                }
            },
            Kind(tr("Radial menu", "Радиальное меню", "Радіальне меню", "轮盘菜单")) {
                if (kbm) ControlTemplates.radial("", tr("Weapon", "Оружие", "Зброя", "武器"), listOf(MacKeys.K1, MacKeys.K2, MacKeys.K3, MacKeys.K4))
                else ControlElement("", ControlElement.Kind.WHEEL, ControlElement.Bind.RADIAL, hw = 5.5f, hh = 5.5f, label = tr("Items", "Предметы",
                    "Предмети", "物品")).apply {
                    for (b in listOf(PadButtons.UP, PadButtons.RIGHT, PadButtons.DOWN, PadButtons.LEFT)) steps += ControlAction.pad(b)
                }
            },
        ))
        val fireMouse = Kind(tr("Fire and aim: LMB", "Огонь с прицелом: ЛКМ", "Вогонь із прицілом: ЛКМ", "开火并瞄准：左键")) {
            ControlTemplates.mouse("", 0, tr("Fire", "Огонь", "Вогонь", "开火"), 0.5f, 0.5f, 0f, 0f, 9f, ControlColors.ACCENT).apply { aim = true }
        }
        val firePad = Kind(tr("Fire and aim: RT", "Огонь с прицелом: RT", "Вогонь із прицілом: RT", "开火并瞄准：RT")) {
            ControlTemplates.pad("", PadButtons.RT, 0.5f, 0.5f, 0f, 0f, 9f, color = ControlColors.ACCENT, label = tr("Fire", "Огонь", "Вогонь", "开火")).apply { aim = true }
        }
        val camMouse = Kind(tr("Touch camera: mouse", "Тач-камера: мышь", "Тач-камера: миша", "触摸视角：鼠标")) { ControlTemplates.touchpad("", ControlElement.Bind.MOUSE_STICK) }
        val camPad = Kind(tr("Touch camera: right stick", "Тач-камера: правый стик", "Тач-камера: правий стік", "触摸视角：右摇杆")) { ControlTemplates.touchpad("", ControlElement.Bind.PAD_STICK_RIGHT) }
        group(tr("Shooting and camera", "Стрельба и камера", "Стрільба й камера", "射击与视角"),
            if (kbm) listOf(fireMouse, camMouse, firePad, camPad) else listOf(firePad, camPad, fireMouse, camMouse))
        val padSticks = listOf(
            Kind(tr("Left stick", "Левый стик", "Лівий стік", "左摇杆")) { ControlElement("", S, ControlElement.Bind.PAD_STICK_LEFT, hw = 14f, hh = 14f) },
            Kind(tr("Right stick", "Правый стик", "Правий стік", "右摇杆")) { ControlElement("", S, ControlElement.Bind.PAD_STICK_RIGHT, hw = 12.5f, hh = 12.5f) },
            Kind(tr("Floating stick with run", "Плавающий стик с бегом", "Плаваючий стік із бігом", "浮动摇杆（含奔跑）")) {
                ControlTemplates.floatingStick("", ControlElement.Bind.PAD_STICK_LEFT, intArrayOf(), "", ControlAction.pad(PadButtons.L3))
            },
            Kind(tr("D-pad", "Крестовина", "Хрестовина", "方向键")) { ControlTemplates.dpad("", ControlElement.Bind.PAD_DPAD, intArrayOf()) },
        )
        val keySticks = listOf(
            Kind(tr("Stick: WASD", "Стик: WASD", "Стік: WASD", "摇杆：WASD")) { ControlTemplates.wasdStick("") },
            Kind(tr("Floating WASD with run", "Плавающий WASD с бегом", "Плаваючий WASD із бігом", "浮动 WASD（含奔跑）")) {
                ControlTemplates.floatingStick("", ControlElement.Bind.KEYS_STICK, intArrayOf(MacKeys.W, MacKeys.S, MacKeys.A, MacKeys.D),
                    "WASD", ControlAction.key(MacKeys.SHIFT))
            },
            Kind(tr("Stick: arrows", "Стик: стрелки", "Стік: стрілки", "摇杆：方向键")) { ControlTemplates.arrowsStick("") },
            Kind(tr("Stick: mouse", "Стик: мышь", "Стік: миша", "摇杆：鼠标")) { ControlTemplates.mouseStick("") },
            Kind(tr("D-pad: arrows", "Крестовина: стрелки", "Хрестовина: стрілки", "方向键：方向键")) {
                ControlTemplates.dpad("", ControlElement.Bind.KEYS_STICK, intArrayOf(MacKeys.UP, MacKeys.DOWN, MacKeys.LEFT, MacKeys.RIGHT))
            },
        )
        group(tr("Sticks and d-pads", "Стики и крестовины", "Стіки й хрестовини", "摇杆与方向键"), if (kbm) keySticks + padSticks else padSticks + keySticks)
        group(tr("Service", "Служебные", "Службові", "服务"), listOf(
            Kind(tr("Hide the controls", "Скрыть управление", "Сховати керування", "隐藏控件")) { ControlTemplates.hideButton(ControlProfile.Type.GAMEPAD) },
            Kind(tr("Next layout", "Следующая раскладка", "Наступна розкладка", "下一个布局")) { ControlTemplates.switchButton() },
            Kind(tr("Touch / mouse", "Тач / мышь", "Тач / миша", "触摸 / 鼠标")) { ControlTemplates.pointerButton() },
            Kind(tr("Menus: right click", "В меню: правый клик", "У меню: правий клік", "菜单：右键")) {
                ControlElement("", B, ControlElement.Bind.RIGHT_CLICK_NEXT, hw = 6.5f, hh = 3.6f, shape = ControlElement.Shape.PILL)
            },
        ))
        card.scrollTo(0, 0)
        openCard(Gravity.END)
    }

    // ---- the game's layouts ----

    private var layoutsBlock: ControlProfilesBlock? = null

    private fun openLayouts() {
        cardElement = null
        val c = cardContent
        c.removeAllViews()
        c.addView(cardTitle(tr("Layouts", "Раскладки", "Розкладки", "布局")))
        val block = ControlProfilesBlock(activity, ui, { profiles ?: ControlStore.load(activity) },
            onChanged = { layoutChanged() }, onEdit = null, inEditor = true, onBeforeReset = { mark() })
        layoutsBlock = block
        c.addView(block.root)
        card.scrollTo(0, 0)
        openCard(Gravity.END)
    }

    /** Another layout was chosen in the card, or this one was reset: the view shows what is selected now. */
    private fun layoutChanged() {
        val v = view ?: return
        val p = profile ?: return
        if (v.profile !== p) {
            history.clear()
            v.profile = p
        } else {
            v.rebuild()
        }
        title.text = tr("Layout: ${p.name}", "Раскладка: ${p.name}", "Розкладка: ${p.name}", "布局：${p.name}")
        paintHistory()
    }

    // ---- the card of one control ----

    private fun delete(el: ControlElement) {
        if (el.isFixed) return
        mark()
        profile?.elements?.remove(el)
        view?.rebuild()  // the selection goes with it, and so does its card
        if (card.visibility == View.VISIBLE) closeCard()
    }

    private fun duplicate(el: ControlElement) {
        val p = profile ?: return
        if (el.isFixed) return
        mark()
        val copy = el.copy().apply {
            id = p.newElementId()
            dx += 8f
            dy += 8f
        }
        p.elements += copy
        view?.rebuild()
        view?.selectElement(copy)
    }

    /** A change of the open control: undo point, the change, a redraw. */
    private fun change(key: String? = null, block: () -> Unit) {
        mark(key)
        block()
        view?.elementChanged()
    }

    /** The same, then the card is built again (the change decides which rows there are). */
    private fun changeAndRebuild(el: ControlElement, block: () -> Unit) {
        change(null, block)
        card.post { if (cardElement === el) openEdit(el, keepScroll = true) }
    }

    /** Changes what a control sends; a name the player did not type follows the new binding. */
    private fun rebind(el: ControlElement, bind: ControlElement.Bind, codes: IntArray) {
        val auto = el.label.isEmpty() || el.label == ControlTemplates.autoLabel(el.bind, el.codes)
        el.bind = bind
        el.codes = codes
        val name = ControlTemplates.autoLabel(bind, codes)
        if (auto) el.label = if (el.kind == ControlElement.Kind.DPAD || el.isService) "" else name
        el.sub = if (bind == ControlElement.Bind.KEY || bind == ControlElement.Bind.MOUSE_BUTTON) name else ""
        if (bind == ControlElement.Bind.MACRO && el.steps.isEmpty()) el.steps += ControlAction.key(MacKeys.E)
    }

    private val buttonBinds = listOf(ControlElement.Bind.KEY, ControlElement.Bind.MOUSE_BUTTON, ControlElement.Bind.PAD_BUTTON,
        ControlElement.Bind.WHEEL_UP, ControlElement.Bind.WHEEL_DOWN, ControlElement.Bind.MACRO, ControlElement.Bind.LAYER,
        ControlElement.Bind.RIGHT_CLICK_NEXT, ControlElement.Bind.POINTER_MODE, ControlElement.Bind.HIDE_CONTROLS,
        ControlElement.Bind.SWITCH_LAYOUT)
    private val stickBinds = listOf(ControlElement.Bind.KEYS_STICK, ControlElement.Bind.MOUSE_STICK,
        ControlElement.Bind.PAD_STICK_LEFT, ControlElement.Bind.PAD_STICK_RIGHT)
    private val dpadBinds = listOf(ControlElement.Bind.PAD_DPAD, ControlElement.Bind.KEYS_STICK)
    private val touchpadBinds = listOf(ControlElement.Bind.MOUSE_STICK, ControlElement.Bind.PAD_STICK_RIGHT, ControlElement.Bind.PAD_STICK_LEFT)

    private fun bindName(b: ControlElement.Bind): String = when (b) {
        ControlElement.Bind.PAD_DPAD -> tr("D-pad of the gamepad", "Крестовина геймпада", "Хрестовина геймпада", "手柄方向键")
        ControlElement.Bind.KEY -> tr("Keyboard key", "Клавиша клавиатуры", "Клавіша клавіатури", "键盘按键")
        ControlElement.Bind.MOUSE_BUTTON -> tr("Mouse button", "Кнопка мыши", "Кнопка миші", "鼠标按键")
        ControlElement.Bind.WHEEL_UP -> tr("Mouse wheel up", "Колесо мыши вверх", "Колесо миші вгору", "鼠标滚轮向上")
        ControlElement.Bind.WHEEL_DOWN -> tr("Mouse wheel down", "Колесо мыши вниз", "Колесо миші вниз", "鼠标滚轮向下")
        ControlElement.Bind.PAD_BUTTON -> tr("Gamepad button", "Кнопка геймпада", "Кнопка геймпада", "手柄按键")
        ControlElement.Bind.RIGHT_CLICK_NEXT -> tr("Menus: the next tap is a right click", "В меню: следующее касание — правый клик",
            "У меню: наступний дотик — правий клік", "菜单：下一次点击相当于右键")
        ControlElement.Bind.KEYS_STICK -> tr("Four keys (WASD, arrows, your own)", "Четыре клавиши (WASD, стрелки, свои)",
            "Чотири клавіші (WASD, стрілки, свої)", "四向键（WASD、方向键或自定义）")
        ControlElement.Bind.MOUSE_STICK -> tr("Mouse movement", "Движение мыши", "Рух миші", "鼠标移动")
        ControlElement.Bind.PAD_STICK_LEFT -> tr("Left stick of the gamepad", "Левый стик геймпада", "Лівий стік геймпада", "手柄左摇杆")
        ControlElement.Bind.PAD_STICK_RIGHT -> tr("Right stick of the gamepad", "Правый стик геймпада", "Правий стік геймпада", "手柄右摇杆")
        ControlElement.Bind.SETTINGS -> tr("Settings", "Настройки", "Налаштування", "设置")
        ControlElement.Bind.KEYBOARD -> tr("Android keyboard", "Клавиатура Android", "Клавіатура Android", "Android 键盘")
        ControlElement.Bind.LAYER -> tr("Shift layer: other buttons send their alternative", "Слой: другие кнопки дают альтернативу",
            "Шар: інші кнопки дають альтернативу", "Shift 层：其他按钮发送其备用按键")
        ControlElement.Bind.MACRO -> tr("Several presses (macro, chord)", "Несколько нажатий (макрос, сочетание)",
            "Кілька натискань (макрос, комбінація)", "多次按键（宏、组合键）")
        ControlElement.Bind.RADIAL -> tr("Radial menu", "Радиальное меню", "Радіальне меню", "轮盘菜单")
        ControlElement.Bind.HIDE_CONTROLS -> tr("Hide / show every control", "Скрыть / показать всё управление", "Сховати / показати все керування", "隐藏 / 显示所有控件")
        ControlElement.Bind.SWITCH_LAYOUT -> tr("The game's next layout", "Следующая раскладка игры", "Наступна розкладка гри", "游戏的下一个布局")
        ControlElement.Bind.POINTER_MODE -> tr("Cursor: touch / mouse", "Курсор: тач / мышь", "Курсор: тач / миша", "光标：触摸 / 鼠标")
    }

    private fun defaultCodes(bind: ControlElement.Bind, old: ControlElement): IntArray = when (bind) {
        ControlElement.Bind.KEY -> intArrayOf(if (old.bind == ControlElement.Bind.KEY) old.codes.firstOrNull() ?: MacKeys.SPACE else MacKeys.SPACE)
        ControlElement.Bind.MOUSE_BUTTON -> intArrayOf(0)
        ControlElement.Bind.PAD_BUTTON -> intArrayOf(PadButtons.A)
        ControlElement.Bind.KEYS_STICK -> intArrayOf(MacKeys.W, MacKeys.S, MacKeys.A, MacKeys.D)
        else -> intArrayOf()
    }

    /** Which direction of a key stick the key grid assigns: 0 up, 1 down, 2 left, 3 right. */
    private var stickDirection = 0

    /** A row "caption: value" with buttons to choose and to clear: a binding picked on its own page of the card. */
    private fun actionRow(caption: String, value: ControlAction?, onChoose: () -> Unit, onClear: (() -> Unit)?): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(ui.label(caption))
            val views = arrayListOf<View>(ui.ghost(value?.name ?: tr("None: choose…", "Нет: выбрать…", "Немає: вибрати…", "无：请选择…"), if (value != null) Ui.TEXT else Ui.ACCENT) { onChoose() })
            if (value != null && onClear != null) views += ui.ghost(tr("Clear", "Убрать", "Прибрати", "清除"), Ui.MUTED) { onClear() }
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                views.forEachIndexed { i, v ->
                    addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, if (i == 0) 2f else 1f).apply {
                        if (i > 0) leftMargin = dp(6)
                    })
                }
            })
        }

    private var pickType = ControlAction.Type.KEY

    /**
     * A page of the card that picks one binding (the layer alternative, a macro step, a sector, the run button of a
     * stick). A tap on a key or button picks it and returns to the control's card.
     */
    private fun openPicker(el: ControlElement, titleText: String, current: ControlAction?, withName: Boolean, onPick: (ControlAction) -> Unit) {
        pickType = current?.type ?: if (profile?.type == ControlProfile.Type.KBM) ControlAction.Type.KEY else ControlAction.Type.PAD
        var name = current?.label ?: ""
        fun build() {
            val c = cardContent
            c.removeAllViews()
            c.addView(cardTitle(titleText) { openEdit(el, keepScroll = true) })
            fun pick(code: Int) {
                onPick(ControlAction(pickType, code, name.trim()))
                openEdit(el, keepScroll = true)
            }
            if (withName) {
                c.addView(ui.label(tr("Name shown in the ring (empty: the key's own)", "Название в кольце (пусто — имя клавиши)",
                    "Назва в кільці (порожньо — назва клавіші)", "轮盘上显示的名称（留空则使用按键自身的名称）")))
                val edit = ui.input(name, mono = false)
                onText(edit) { name = it }
                c.addView(edit)
            }
            c.addView(ui.label(tr("What it sends", "Что отправляет", "Що надсилає", "发送内容"), top = 12))
            val types = listOf(ControlAction.Type.KEY, ControlAction.Type.MOUSE, ControlAction.Type.PAD, ControlAction.Type.WHEEL_UP, ControlAction.Type.WHEEL_DOWN)
            c.addView(ui.segmented(listOf(tr("Key", "Клавиша", "Клавіша", "按键"), tr("Mouse", "Мышь", "Миша", "鼠标"), tr("Gamepad", "Геймпад", "Геймпад", "手柄"), tr("Wheel ↑", "Колесо ↑", "Колесо ↑", "滚轮 ↑"), tr("Wheel ↓", "Колесо ↓",
                "Колесо ↓", "滚轮 ↓")),
                types.indexOf(pickType).coerceAtLeast(0)) { i ->
                pickType = types[i]
                card.post { build() }
            }.first)
            when (pickType) {
                ControlAction.Type.KEY -> c.addView(ui.chips(MacKeys.ALL.map { it.second }, 6,
                    isOn = { current?.type == ControlAction.Type.KEY && MacKeys.ALL[it].first == current.code }) { i -> pick(MacKeys.ALL[i].first) }.first, ui.full(c, 10))
                ControlAction.Type.MOUSE -> c.addView(ui.chips(listOf(0, 1, 2).map { ControlTemplates.mouseButtonName(it) }, 3,
                    isOn = { current?.type == ControlAction.Type.MOUSE && it == current.code }) { i -> pick(i) }.first, ui.full(c, 10))
                ControlAction.Type.PAD -> c.addView(ui.chips(PadButtons.ALL.map { it.second }, 4,
                    isOn = { current?.type == ControlAction.Type.PAD && PadButtons.ALL[it].first == current.code }) { i -> pick(PadButtons.ALL[i].first) }.first, ui.full(c, 10))
                else -> c.addView(ui.ghost(tr("Choose the wheel", "Выбрать колесо", "Вибрати колесо", "选择滚轮"), Ui.ACCENT) { pick(0) }, ui.full(c, 10))
            }
            card.scrollTo(0, 0)
        }
        build()
    }

    private fun openEdit(el: ControlElement, keepScroll: Boolean = false) {
        val scrollY = if (keepScroll) card.scrollY else 0
        if (cardElement !== el) stickDirection = 0
        cardElement = el
        val c = cardContent
        c.removeAllViews()
        val isDpad = el.kind == ControlElement.Kind.DPAD
        val isStick = el.kind == ControlElement.Kind.STICK
        val isTouchpad = el.kind == ControlElement.Kind.TOUCHPAD
        val isWheel = el.kind == ControlElement.Kind.WHEEL
        val isButton = el.kind == ControlElement.Kind.BUTTON
        val isKbm = profile?.type == ControlProfile.Type.KBM
        c.addView(cardTitle(kindName(el)))
        var labelEdit: EditText? = null
        var typing = false
        fun syncLabel() {
            val e = labelEdit ?: return
            if (e.text.toString() != el.label) {
                typing = true
                e.setText(el.label)
                typing = false
            }
        }

        when (el.bind) {
            ControlElement.Bind.KEYBOARD -> c.addView(ui.body(tr("Opens the Android keyboard for the game's text fields (a name, a chat). It can be moved, resized and restyled, but every layout keeps it.",
                "Открывает клавиатуру Android для текстовых полей игры (имя, чат). Её можно двигать, менять размер и вид, но она есть в каждой раскладке.",
                "Відкриває клавіатуру Android для текстових полів гри (ім'я, чат). Її можна рухати, змінювати розмір і " +
                "вигляд, але вона є в кожній розкладці.", "打开 Android 键盘，供游戏内文本框输入（如名称、聊天）。可移动、缩放和更改样式，但所有布局都会保留它。"), Ui.MUTED, 12.5f))
            ControlElement.Bind.SETTINGS -> c.addView(ui.body(tr("Opens the settings in the game. It can be moved, resized and restyled, but every layout keeps it.",
                "Открывает настройки в игре. Её можно двигать, менять размер и вид, но она есть в каждой раскладке.",
                "Відкриває налаштування в грі. Її можна рухати, змінювати розмір і вигляд, але вона є в кожній розкладці.", "在游戏内打开设置。可移动、缩放和更改样式，但所有布局都会保留它。"), Ui.MUTED, 12.5f))
            ControlElement.Bind.HIDE_CONTROLS -> c.addView(ui.body(tr("A tap hides every control but the service buttons, the next tap brings them back. The camera swipe and the cursor keep working.",
                "Касание убирает с экрана всё, кроме служебных кнопок; следующее — возвращает. Свайп камеры и курсор продолжают работать.",
                "Дотик прибирає з екрана все, крім службових кнопок; наступний — повертає. Свайп камери й курсор працюють далі.", "点一下会隐藏除服务按钮外的所有控件，再点一下恢复显示。相机滑动和光标仍可正常使用。"), Ui.MUTED, 12.5f))
            ControlElement.Bind.SWITCH_LAYOUT -> c.addView(ui.body(tr("A tap puts the game's next layout on screen (on foot / driving, gamepad / keys).",
                "Касание выводит следующую раскладку игры (пешком / за рулём, геймпад / клавиши).",
                "Дотик виводить наступну розкладку гри (пішки / за кермом, геймпад / клавіші).", "点一下会切换到游戏的下一个布局（步行 / 驾驶、手柄 / 键鼠）。"), Ui.MUTED, 12.5f))
            ControlElement.Bind.POINTER_MODE -> c.addView(ui.body(tr("A tap switches what a finger does in a keyboard-and-mouse layout while the game shows its cursor: the cursor is under the finger (touch), or the finger steers a pointer, as on a laptop's trackpad (mouse).",
                "Касание переключает, что делает палец в раскладке «клавиатура и мышь», пока игра показывает курсор: курсор под пальцем (тач) или палец ведёт стрелку, как на тачпаде ноутбука (мышь).",
                "Дотик перемикає, що робить палець у розкладці «клавіатура і миша», поки гра показує курсор: курсор під " +
                "пальцем (тач) чи палець веде стрілку, як на тачпаді ноутбука (миша).", "点一下可切换键鼠布局中手指的作用（当游戏显示光标时）：光标位于手指下方（触摸），或由手指操控指针，类似笔记本触控板（鼠标）。"), Ui.MUTED, 12.5f))
            else -> {}
        }

        if (!el.isFixed) {
            // ---- what it sends ----
            val binds = when {
                isDpad -> dpadBinds
                isStick -> stickBinds
                isTouchpad -> touchpadBinds
                isWheel -> emptyList()
                else -> buttonBinds
            }
            if (binds.isNotEmpty()) {
                c.addView(ui.label(if (isTouchpad) tr("The swipe turns the camera with", "Свайп поворачивает камеру через",
                    "Свайп повертає камеру через", "滑动时旋转视角的方式") else tr("Action", "Действие",
                    "Дія", "动作"), top = 12))
                c.addView(ui.select(binds.map { bindName(it) }, binds.indexOf(el.bind).coerceAtLeast(0)) { i ->
                    changeAndRebuild(el) { rebind(el, binds[i], defaultCodes(binds[i], el)) }
                }.first)
            }
            val keyNames = MacKeys.ALL.map { it.second }
            when (el.bind) {
                ControlElement.Bind.KEY -> {
                    c.addView(ui.label(tr("Key", "Клавиша", "Клавіша", "按键")))
                    c.addView(ui.chips(keyNames, 6, isOn = { MacKeys.ALL[it].first == el.codes.firstOrNull() }) { i ->
                        change { rebind(el, el.bind, intArrayOf(MacKeys.ALL[i].first)) }
                        syncLabel()
                    }.first)
                }
                ControlElement.Bind.MOUSE_BUTTON -> {
                    c.addView(ui.label(tr("Button", "Кнопка", "Кнопка", "按钮")))
                    c.addView(ui.segmented(listOf(0, 1, 2).map { ControlTemplates.mouseButtonName(it) },
                        (el.codes.firstOrNull() ?: 0).coerceIn(0, 2)) { i ->
                        change { rebind(el, el.bind, intArrayOf(i)) }
                        syncLabel()
                    }.first)
                }
                ControlElement.Bind.PAD_BUTTON -> {
                    c.addView(ui.label(tr("Button", "Кнопка", "Кнопка", "按钮")))
                    c.addView(ui.chips(PadButtons.ALL.map { it.second }, 4, isOn = { PadButtons.ALL[it].first == el.codes.firstOrNull() }) { i ->
                        change { rebind(el, el.bind, intArrayOf(PadButtons.ALL[i].first)) }
                        syncLabel()
                    }.first)
                }
                ControlElement.Bind.KEYS_STICK -> {
                    val codes = if (el.codes.size >= 4) el.codes else intArrayOf(MacKeys.W, MacKeys.S, MacKeys.A, MacKeys.D)
                    c.addView(ui.row(
                        ui.ghost("WASD", Ui.TEXT) {
                            changeAndRebuild(el) { rebind(el, el.bind, intArrayOf(MacKeys.W, MacKeys.S, MacKeys.A, MacKeys.D)) }
                        },
                        ui.ghost(tr("Arrows", "Стрелки", "Стрілки", "方向键"), Ui.TEXT) {
                            changeAndRebuild(el) { rebind(el, el.bind, intArrayOf(MacKeys.UP, MacKeys.DOWN, MacKeys.LEFT, MacKeys.RIGHT)) }
                        },
                    ))
                    c.addView(ui.label(tr("Your own keys: pick a direction, then its key", "Свои клавиши: выберите направление, затем клавишу",
                        "Свої клавіші: виберіть напрямок, потім клавішу", "自定义按键：先选择方向，再选择对应按键")))
                    val arrows = listOf("↑", "↓", "←", "→")
                    c.addView(ui.segmented(arrows.mapIndexed { i, a -> "$a ${MacKeys.name(codes[i])}" }, stickDirection) { i ->
                        stickDirection = i
                        card.post { if (cardElement === el) openEdit(el, keepScroll = true) }
                    }.first)
                    c.addView(ui.chips(keyNames, 6, isOn = { MacKeys.ALL[it].first == codes[stickDirection] }) { i ->
                        val next = codes.copyOf(4)
                        next[stickDirection] = MacKeys.ALL[i].first
                        changeAndRebuild(el) { rebind(el, el.bind, next) }
                    }.first, ui.full(c, 8))
                }
                ControlElement.Bind.MACRO, ControlElement.Bind.RADIAL -> buildSteps(c, el)
                ControlElement.Bind.LAYER -> c.addView(ui.body(tr("While it is on, every button that has an alternative (set in that button's card) sends it instead: twice the buttons in the same space.",
                    "Пока слой включён, кнопки, у которых задана альтернатива (в карточке самой кнопки), отправляют её: вдвое больше действий на тех же кнопках.",
                    "Поки шар увімкнено, кнопки, у яких задано альтернативу (у картці самої кнопки), надсилають її: удвічі " +
                    "більше дій на тих самих кнопках.", "开启后，所有设置了备用按键的按钮都会改发备用按键（在该按钮的卡片中设置）：同样空间内按钮数量翻倍。"), Ui.DIM, 12f))
                else -> {}
            }

            // ---- how it is pressed ----
            val holds = el.bind == ControlElement.Bind.KEY || el.bind == ControlElement.Bind.MOUSE_BUTTON ||
                el.bind == ControlElement.Bind.PAD_BUTTON || (el.bind == ControlElement.Bind.MACRO && el.chord)
            if (isButton && (holds || el.bind == ControlElement.Bind.LAYER)) {
                c.addView(section(tr("How it is pressed", "Как нажимается", "Як натискається", "按下方式")))
                val modes = if (el.bind == ControlElement.Bind.LAYER) listOf(ControlElement.Press.HOLD, ControlElement.Press.TOGGLE)
                else listOf(ControlElement.Press.HOLD, ControlElement.Press.TOGGLE, ControlElement.Press.TURBO)
                val names = mapOf(ControlElement.Press.HOLD to tr("Hold", "Удержание", "Утримання", "按住"), ControlElement.Press.TOGGLE to tr("Toggle", "Тогл", "Тогл", "切换"),
                    ControlElement.Press.TURBO to tr("Turbo", "Турбо", "Турбо", "连发"))
                c.addView(ui.segmented(modes.map { names[it] ?: "" }, modes.indexOf(el.press).coerceAtLeast(0)) { i ->
                    changeAndRebuild(el) { el.press = modes[i] }
                }.first, ui.full(c, 8))
                c.addView(ui.body(when (el.press) {
                    ControlElement.Press.HOLD -> tr("Held while the finger is on it.", "Зажато, пока палец на кнопке.",
                        "Затиснуто, поки палець на кнопці.", "手指按住时保持按下。")
                    ControlElement.Press.TOGGLE -> tr("A tap presses and holds it, the next tap lets go (run, aim, crouch).", "Касание зажимает, следующее — отпускает (бег, прицел, присед).",
                        "Дотик затискає, наступний — відпускає (біг, приціл, присід).", "点一下按下并保持，再点一下松开（奔跑、瞄准、蹲下）。")
                    ControlElement.Press.TURBO -> tr("Pressed again and again while the finger is on it.", "Пока палец на кнопке, нажимается снова и снова.",
                        "Поки палець на кнопці, натискається знову і знову.", "手指按住时反复触发。")
                }, Ui.DIM, 12f))
                if (el.press == ControlElement.Press.TURBO) {
                    c.addView(ui.slider(tr("Presses per second", "Нажатий в секунду", "Натискань за секунду", "每秒触发次数"), 2, 30, el.turboHz, { "$it" },
                        onChange = { v -> change("turbo") { el.turboHz = v } }).first)
                }
            }
            if (isButton && holds) {
                c.addView(ui.toggle(tr("Aim with the same finger", "Прицеливание тем же пальцем", "Прицілювання тим самим пальцем", "同一根手指瞄准"),
                    tr("While it is held, moving the finger turns the camera: fire and aim with one thumb.",
                        "Пока кнопка зажата, движение пальца поворачивает камеру: стрельба и прицел одним пальцем.",
                        "Поки кнопку затиснуто, рух пальця повертає камеру: стрільба і приціл одним пальцем.", "按住时移动手指即可转动视角：一根拇指同时开火和瞄准。"),
                    el.aim) { on -> changeAndRebuild(el) { el.aim = on } }.first)
                if (el.aim) {
                    val looks = listOf(ControlElement.Look.AUTO, ControlElement.Look.MOUSE, ControlElement.Look.STICK_RIGHT)
                    c.addView(ui.label(tr("The camera turns with", "Камера поворачивается через", "Камера повертається через", "视角旋转方式")))
                    c.addView(ui.segmented(listOf(tr("Auto", "Авто", "Авто", "自动"), tr("Mouse", "Мышь", "Миша", "鼠标"), tr("Right stick", "Правый стик", "Правий стік", "右摇杆")),
                        looks.indexOf(el.aimTo).coerceAtLeast(0)) { i -> change { el.aimTo = looks[i] } }.first)
                    buildLook(c, el)
                }
                c.addView(ui.toggle(tr("Gyroscope while it is on", "Гироскоп, пока включена", "Гіроскоп, поки увімкнена", "按住时使用陀螺仪"),
                    tr("Tilting the phone aims while this button is held or latched (settings → Gyroscope: \"With marked buttons\").",
                        "Наклон телефона прицеливает, пока кнопка зажата или включена (настройки → Гироскоп: «С отмеченными кнопками»).",
                        "Нахил телефона прицілює, поки кнопку затиснуто або увімкнено (налаштування → Гіроскоп: «З " +
                        "позначеними кнопками»).", "按住或锁定此按钮时，倾斜手机即可瞄准（设置 → 陀螺仪：“使用标记按钮时”）。"),
                    el.gyro) { on -> change { el.gyro = on } }.first)
            }
            if (isButton && (el.bind == ControlElement.Bind.KEY || el.bind == ControlElement.Bind.MOUSE_BUTTON ||
                    el.bind == ControlElement.Bind.PAD_BUTTON || el.bind == ControlElement.Bind.WHEEL_UP || el.bind == ControlElement.Bind.WHEEL_DOWN)) {
                c.addView(actionRow(tr("With the shift layer on it sends", "При включённом слое отправляет", "Коли шар увімкнено, надсилає", "开启 Shift 层时发送"), el.alt,
                    onChoose = {
                        openPicker(el, tr("Alternative", "Альтернатива", "Альтернатива", "备用按键"), el.alt, withName = false) { a -> change { el.alt = a } }
                    },
                    onClear = { changeAndRebuild(el) { el.alt = null } }))
            }

            // ---- sticks and the camera area ----
            if (isStick) {
                c.addView(section(tr("Stick", "Стик", "Стік", "摇杆")))
                c.addView(ui.toggle(tr("Floating", "Плавающий", "Плаваючий", "浮动"),
                    tr("Its centre is where the thumb lands inside the area; the box on screen is that area.",
                        "Центр там, где коснулся палец внутри зоны; рамка на экране — эта зона.",
                        "Центр там, де торкнувся палець усередині зони; рамка на екрані — ця зона.", "摇杆中心位于拇指在区域内的落点；屏幕上的方框就是该区域。"),
                    el.floating) { on ->
                    changeAndRebuild(el) {
                        el.floating = on
                        if (on) {
                            el.hw = el.hw.coerceAtLeast(26f)
                            el.hh = el.hh.coerceAtLeast(26f)
                        } else {
                            val r = minOf(el.hw, el.hh).coerceAtMost(16f)
                            el.hw = r
                            el.hh = r
                        }
                    }
                }.first)
                c.addView(ui.slider(tr("Dead zone, % of the range", "Мёртвая зона, % хода", "Мертва зона, % ходу", "死区，占范围百分比"), 0, 40, el.dead, { "$it" },
                    onChange = { v -> change("dead") { el.dead = v } }, step = 2).first)
                if (el.bind != ControlElement.Bind.KEYS_STICK) {
                    val curves = listOf(100, 150, 200)
                    c.addView(ui.label(tr("Response", "Отклик", "Відгук", "响应曲线")))
                    c.addView(ui.segmented(listOf(tr("Linear", "Линейный", "Лінійний", "线性"), tr("Smooth", "Плавный", "Плавний", "平滑"), tr("Precise", "Точный", "Точний", "精准")),
                        curves.indexOfFirst { it >= el.curve }.coerceAtLeast(0)) { i -> change { el.curve = curves[i] } }.first)
                    c.addView(ui.body(tr("Smooth and precise make small moves near the centre finer.", "Плавный и точный делают малые отклонения у центра тоньше.",
                        "Плавний і точний роблять малі відхилення біля центру тоншими.", "平滑和精准会让中心附近的小幅移动更细腻。"), Ui.DIM, 12f))
                }
                c.addView(actionRow(tr("Held at the edge (run stick)", "Зажимается у края (стик бега)", "Затискається біля краю (стік бігу)", "推到底时执行（奔跑摇杆）"), el.edge,
                    onChoose = {
                        openPicker(el, tr("Held at the edge", "Зажимается у края", "Затискається біля краю", "推到底时触发"), el.edge, withName = false) { a -> change { el.edge = a } }
                    },
                    onClear = { changeAndRebuild(el) { el.edge = null } }))
                if (el.edge != null) {
                    c.addView(ui.slider(tr("The edge starts at, % of the range", "Край начинается с, % хода", "Край починається з, % ходу", "边缘起始位置，占范围百分比"), 60, 100, el.edgeAt, { "$it" },
                        onChange = { v -> change("edge") { el.edgeAt = v } }, step = 2).first)
                }
                if (el.bind == ControlElement.Bind.MOUSE_STICK) buildLook(c, el)
            }
            if (isTouchpad) {
                buildLook(c, el)
                c.addView(ui.body(tr("Buttons and sticks standing on the area keep working: it takes only the touches that land on nothing else.",
                    "Кнопки и стики поверх зоны работают как обычно: зоне достаются только касания мимо них.",
                    "Кнопки й стіки поверх зони працюють як зазвичай: зоні дістаються лише дотики повз них.", "位于该区域上的按钮和摇杆仍可正常使用：它只接收落在空白处的触摸。"), Ui.DIM, 12f))
            }

            // ---- name ----
            if (!el.isService && !isDpad) {
                c.addView(section(tr("Look", "Вид", "Вигляд", "外观")))
                c.addView(ui.label(tr("Name on the control", "Надпись", "Напис", "控件上显示的名称")))
                val edit = ui.input(el.label, mono = false)
                labelEdit = edit
                onText(edit) { s ->
                    if (!typing) change("label") { el.label = s }
                }
                c.addView(edit)
            } else {
                c.addView(section(tr("Look", "Вид", "Вигляд", "外观")))
            }
        } else {
            c.addView(section(tr("Look", "Вид", "Вигляд", "外观")))
        }

        // ---- look ----
        if (isButton || isWheel) {
            c.addView(ui.label(tr("Shape", "Форма", "Форма", "形状")))
            val shapes = listOf(ControlElement.Shape.CIRCLE, ControlElement.Shape.ROUNDED, ControlElement.Shape.SQUARE, ControlElement.Shape.PILL)
            c.addView(ui.segmented(listOf(tr("Circle", "Круг", "Коло", "圆形"), tr("Rounded", "Скругл.", "Заокругл.", "圆角"), tr("Square", "Квадрат", "Квадрат", "方形"), tr("Pill", "Капсула", "Капсула", "胶囊形")),
                shapes.indexOf(el.shape).coerceAtLeast(0)) { i ->
                changeAndRebuild(el) { el.shape = shapes[i] }
            }.first)
        }
        c.addView(ui.label(tr("Colour", "Цвет", "Колір", "颜色")))
        val palette = ControlColors.PALETTE.map { it.first }
        val hex = ui.input(String.format("#%06X", el.color and 0xFFFFFF))
        var hexTyping = false
        val (swatchRow, setSwatch) = ui.swatches(palette, palette.indexOf(el.color)) { i ->
            change { el.color = palette[i] }
            hexTyping = true
            hex.setText(String.format("#%06X", el.color and 0xFFFFFF))
            hexTyping = false
        }
        c.addView(swatchRow)
        c.addView(ui.body(tr("White controls light up with the app's accent; a coloured one lights up with its own colour.",
            "Белые элементы при нажатии подсвечиваются акцентом приложения, цветные — своим цветом.",
            "Білі елементи під час натискання підсвічуються акцентом застосунку, кольорові — своїм кольором.", "白色控件使用应用主题色高亮；彩色控件使用自身颜色高亮。"), Ui.DIM, 12f))
        c.addView(ui.label(tr("Any colour, #RRGGBB", "Любой цвет, #RRGGBB", "Будь-який колір, #RRGGBB", "任意颜色，#RRGGBB"), top = 8))
        onText(hex) { s ->
            if (hexTyping) return@onText
            val digits = s.trim().removePrefix("#")
            if (digits.length == 6) digits.toIntOrNull(16)?.let { rgb ->
                change("hex") { el.color = rgb or 0xFF000000.toInt() }
                setSwatch(palette.indexOf(el.color))
            }
        }
        c.addView(hex)
        c.addView(ui.slider(tr("Opacity, % of the layout's", "Непрозрачность, % от общей", "Непрозорість, % від загальної", "不透明度，占布局设置的百分比"), 20, 100, el.alpha, { "$it" },
            onChange = { v -> change("alpha") { el.alpha = v } }, step = 5).first)

        // ---- size ----
        fun size(v: Float) = (v * 2).roundToInt()
        val maxSize = if (el.isZone) (ControlElement.MAX_ZONE_HALF * 2).toInt() else 80
        val one = isDpad || (isStick && !el.floating) || ((isButton || isWheel) && el.shape == ControlElement.Shape.CIRCLE)
        if (one) {
            c.addView(ui.slider(tr("Size, % of the screen height", "Размер, % высоты экрана", "Розмір, % висоти екрана", "尺寸，占屏幕高度百分比"), 4, maxSize, size(el.hw), { "$it" },
                onChange = { v ->
                    change("size") {
                        el.hw = v / 2f
                        el.hh = v / 2f
                    }
                }).first)
        } else {
            c.addView(ui.slider(tr("Width, % of the screen height", "Ширина, % высоты экрана", "Ширина, % висоти екрана", "宽度，占屏幕高度百分比"), 4, maxSize, size(el.hw), { "$it" },
                onChange = { v -> change("width") { el.hw = v / 2f } }).first)
            c.addView(ui.slider(tr("Height, % of the screen height", "Высота, % высоты экрана", "Висота, % висоти екрана", "高度，占屏幕高度百分比"), 4, maxSize, size(el.hh), { "$it" },
                onChange = { v -> change("height") { el.hh = v / 2f } }).first)
        }

        // ---- when it is shown ----
        if (!el.isService && isKbm) {
            c.addView(ui.label(tr("When it is shown", "Когда показывать", "Коли показувати", "显示时机")))
            val modes = listOf(ControlElement.Mode.GAME, ControlElement.Mode.MENU, ControlElement.Mode.BOTH)
            c.addView(ui.segmented(listOf(tr("In game", "В игре", "У грі", "游戏内"), tr("In menus", "В меню", "У меню", "菜单中"), tr("Always", "Всегда", "Завжди", "始终")),
                modes.indexOf(el.mode).coerceAtLeast(0)) { i -> change { el.mode = modes[i] } }.first)
            c.addView(ui.body(tr("\"In game\": while the game holds the cursor (camera control). \"In menus\": while the cursor is free.",
                "«В игре» — пока игра удерживает курсор (управление камерой). «В меню» — пока курсор свободен.",
                "«У грі» — поки гра утримує курсор (керування камерою). «У меню» — поки курсор вільний.", "“游戏内”：游戏锁定光标时（视角控制）。“菜单中”：光标空闲时。"), Ui.DIM, 12f))
        }
        if (!el.isFixed) {
            c.addView(ui.row(
                ui.ghost(tr("Duplicate", "Дублировать", "Дублювати", "复制一份"), Ui.TEXT) { duplicate(el) },
                ui.ghost(tr("Delete", "Удалить", "Видалити", "删除"), Ui.DANGER) { delete(el) },
            ))
        }
        // The card stands on the side away from the control, so the control stays in view while it changes.
        val item = view?.selected
        val right = item != null && item.cx > (view?.width ?: 0) / 2f
        openCard(if (right) Gravity.START else Gravity.END)
        card.post { card.scrollTo(0, scrollY) }
    }

    /** Camera speed and direction of a control that turns the camera: an aim button, a touchpad, a mouse stick. */
    private fun buildLook(c: LinearLayout, el: ControlElement) {
        c.addView(ui.slider(tr("Camera speed, % of the look sensitivity", "Скорость камеры, % от чувствительности обзора",
            "Швидкість камери, % від чутливості огляду", "视角速度，占视角灵敏度百分比"), 20, 300, el.sens, { "$it %" },
            onChange = { v -> change("sens") { el.sens = v } }, step = 10).first)
        c.addView(ui.toggle(tr("Invert up / down", "Инверсия по вертикали", "Інверсія по вертикалі", "反转上下"), "", el.invertY) { on -> change { el.invertY = on } }.first)
        c.addView(ui.toggle(tr("Invert left / right", "Инверсия по горизонтали", "Інверсія по горизонталі", "反转左右"), "", el.invertX) { on -> change { el.invertX = on } }.first)
    }

    /** The steps of a macro, or the sectors of a radial menu: a list to reorder by removing and adding. */
    private fun buildSteps(c: LinearLayout, el: ControlElement) {
        val radial = el.bind == ControlElement.Bind.RADIAL
        c.addView(ui.label(if (radial) tr("Sectors, clockwise from the top", "Секторы, по часовой стрелке сверху",
            "Сектори, за годинниковою стрілкою згори", "扇区数量，从顶部顺时针排列") else tr("Presses", "Нажатия",
            "Натискання", "按键次数")))
        el.steps.forEachIndexed { i, step ->
            c.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, if (i > 0) dp(6) else 0, 0, 0)
                addView(ui.ghost("${i + 1}. ${step.name}" + if (step.label.isNotEmpty()) " (${step.autoName})" else "", Ui.TEXT) {
                    openPicker(el, if (radial) tr("Sector ${i + 1}", "Сектор ${i + 1}", "Сектор ${i + 1}", "扇区 ${i + 1}") else tr("Press ${i + 1}", "Нажатие ${i + 1}",
                        "Натискання ${i + 1}", "按键 ${i + 1}"), step, withName = radial) { a ->
                        change { el.steps[i] = a }
                    }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                if (el.steps.size > 1) {
                    addView(ui.ghost("✕", Ui.MUTED) { changeAndRebuild(el) { el.steps.removeAt(i) } },
                        LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
                }
            })
        }
        val limit = if (radial) 8 else 12
        if (el.steps.size < limit) {
            c.addView(ui.ghost(if (radial) tr("Add a sector", "Добавить сектор", "Додати сектор", "添加扇区") else tr("Add a press", "Добавить нажатие", "Додати натискання", "添加按键"), Ui.ACCENT) {
                openPicker(el, if (radial) tr("New sector", "Новый сектор", "Новий сектор", "新扇区") else tr("New press", "Новое нажатие", "Нове натискання", "新按键"), null, withName = radial) { a ->
                    change { el.steps += a }
                }
            }, ui.full(c, 8))
        }
        if (radial) {
            c.addView(ui.body(tr("Hold the button, slide towards a sector and let go: its key is tapped. Letting go in the middle does nothing.",
                "Зажмите кнопку, сдвиньте палец к сектору и отпустите — нажмётся его клавиша. Отпускание в центре ничего не делает.",
                "Затисніть кнопку, зсуньте палець до сектора й відпустіть — натиснеться його клавіша. Відпускання в центрі " +
                "нічого не робить.", "按住按钮，滑向某个扇区后松开：将点按该扇区的按键。在中间松开则不做任何操作。"), Ui.DIM, 12f))
            return
        }
        c.addView(ui.toggle(tr("All together (chord)", "Все вместе (сочетание)", "Усі разом (комбінація)", "同时按下（组合键）"),
            tr("Every press is held while the button is, like Ctrl+C. Off: one after another.",
                "Все нажатия держатся, пока зажата кнопка, как Ctrl+C. Выкл — по очереди.",
                "Усі натискання тримаються, поки затиснуто кнопку, як Ctrl+C. Вимк — по черзі.", "按住按钮期间所有按键同时保持按下，类似 Ctrl+C。关闭：依次执行。"),
            el.chord) { on -> changeAndRebuild(el) { el.chord = on } }.first)
        if (!el.chord) {
            c.addView(ui.slider(tr("Length of a press and the pause, ms", "Длина нажатия и пауза, мс", "Тривалість натискання і пауза, мс", "按键时长与间隔，毫秒"), 20, 400, el.stepMs, { "$it" },
                onChange = { v -> change("stepMs") { el.stepMs = v } }, step = 10).first)
        }
    }

    // ---------------------------------------------------------------- show / hide

    fun show(view: ControlsView, profiles: ControlProfiles) {
        this.view = view
        this.profiles = profiles
        history.clear()
        title.text = tr("Layout: ${profiles.selected.name}", "Раскладка: ${profiles.selected.name}", "Розкладка: ${profiles.selected.name}", "布局：${profiles.selected.name}")
        view.onSelectionChanged = { showSelection(it) }
        view.onBeforeEdit = { key -> mark(key) }
        view.onSelectedTap = { openEdit(it.el) }
        // A size set on the screen: the open card's sliders follow.
        view.onResized = { if (card.visibility == View.VISIBLE && cardElement === it.el) openEdit(it.el, keepScroll = true) }
        card.visibility = View.GONE
        bar.visibility = View.VISIBLE
        cardElement = null
        showSelection(null)
        paintHistory()
        paintSnap()
        root.visibility = View.VISIBLE
        root.bringToFront()
    }

    fun hide() {
        hideKeyboard()
        view?.onSelectionChanged = null
        view?.onBeforeEdit = null
        view?.onSelectedTap = null
        view?.onResized = null
        view = null
        profiles = null
        layoutsBlock = null
        root.visibility = View.GONE
    }
}

/**
 * The block "which layout is on screen": a drop-down of the game's layouts, add (a virtual gamepad or keyboard and
 * mouse, from a template or as a copy), rename, reset to the template, delete, and export / import as JSON (the
 * clipboard everywhere; a file where the screen can open the system's file picker). The same block stands in the
 * launcher's game screen, in the in-game panel and in the editor; [profiles] gives the list each side holds.
 */
class ControlProfilesBlock(
    private val activity: Activity,
    private val ui: UiKit,
    private val profiles: () -> ControlProfiles,
    /** The layout on screen changed (another one chosen, or this one reset): the list is already saved. */
    private val onChanged: () -> Unit,
    /** Opens the layout editor (the in-game panel only). */
    private val onEdit: (() -> Unit)?,
    /** The block stands in the editor itself. */
    private val inEditor: Boolean = false,
    /** The layout on screen is about to be reset (the editor's undo point). */
    private val onBeforeReset: (() -> Unit)? = null,
    /** Saves a layout's JSON to a file the player picks: suggested file name, text (the launcher). */
    private val onExportFile: ((String, String) -> Unit)? = null,
    /** Asks the player for a JSON file; the screen then calls [importText] with its text (the launcher). */
    private val onImportFile: (() -> Unit)? = null,
) {
    val root: LinearLayout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var form = FORM_NONE

    private companion object {
        const val FORM_NONE = 0
        const val FORM_ADD = 1
        const val FORM_RENAME = 2
        const val FORM_SHARE = 3
    }

    private fun typeName(t: ControlProfile.Type): String =
        if (t == ControlProfile.Type.KBM) tr("keyboard and mouse", "клавиатура и мышь", "клавіатура і миша", "键盘和鼠标") else tr("gamepad", "геймпад", "геймпад", "手柄")

    private fun commit(notify: Boolean = true) {
        ControlStore.save(activity, profiles())
        if (notify) onChanged()
        refresh()
    }

    /** Adds the layouts a JSON text holds and puts the first of them on screen. False: the text holds no layout. */
    fun importText(text: String): Boolean {
        val all = profiles()
        val added = all.importText(text)
        if (added.isEmpty()) {
            Toast.makeText(activity, tr("No layout in this text", "В этом тексте нет раскладки", "У цьому тексті немає розкладки", "此文本中没有布局"), Toast.LENGTH_SHORT).show()
            return false
        }
        all.select(added.first().id)
        form = FORM_NONE
        commit()
        Toast.makeText(activity, tr("Imported: ${added.joinToString { it.name }}", "Импортировано: ${added.joinToString { it.name }}",
            "Імпортовано: ${added.joinToString { it.name }}", "已导入：${added.joinToString { it.name }}"), Toast.LENGTH_SHORT).show()
        return true
    }

    /** Builds the block again from the list (after a change here or on the other side: launcher / game). */
    fun refresh() {
        val all = profiles()
        val cur = all.selected
        root.removeAllViews()
        root.addView(ui.label(tr("Layout", "Раскладка", "Розкладка", "布局"), top = 4))
        root.addView(ui.select(all.profiles.map { p -> if (all.isBuiltIn(p)) p.name else "${p.name} · ${typeName(p.type)}" },
            all.profiles.indexOf(cur)) { i ->
            all.select(all.profiles[i].id)
            form = FORM_NONE
            commit()
        }.first)
        root.addView(ui.body(if (cur.type == ControlProfile.Type.KBM)
            tr("Touches act as keyboard and mouse: buttons are keys, a swipe on the free part of the screen (or in the " +
                "camera area) turns the camera; in menus a finger is the cursor, two fingers scroll.",
                "Касания работают как клавиатура и мышь: кнопки — клавиши, свайп по свободной части экрана (или в зоне " +
                "камеры) — обзор; в меню палец — курсор, два пальца — прокрутка.",
                "Дотики працюють як клавіатура і миша: кнопки — клавіші, свайп по вільній частині екрана (або в зоні " +
                "камери) — огляд; у меню палець — курсор, два пальці — прокручування.", "触摸操作相当于键盘和鼠标：按钮对应按键，在屏幕空白处（或视角区域）滑动可转动视角；菜单中单指为光标，双指滚动。")
        else tr("The game sees a connected controller.", "Игра видит подключённый контроллер.", "Гра бачить підключений контролер.", "游戏会识别到一个已连接的手柄。"), Ui.MUTED, 12f))

        when (form) {
            FORM_ADD -> buildAdd(all, cur)
            FORM_RENAME -> buildRename(cur)
            FORM_SHARE -> buildShare(all, cur)
            else -> buildButtons(all, cur)
        }
    }

    private fun buildButtons(all: ControlProfiles, cur: ControlProfile) {
        val first = ArrayList<View>()
        if (onEdit != null) first += ui.ghost(tr("Edit layout", "Изменить раскладку", "Змінити розкладку", "编辑布局"), Ui.ACCENT) { onEdit.invoke() }
        first += ui.ghost(tr("New layout", "Новая раскладка", "Нова розкладка", "新建布局"), if (onEdit != null) Ui.TEXT else Ui.ACCENT) {
            form = FORM_ADD
            refresh()
        }
        root.addView(ui.row(*first.toTypedArray()))
        val resetBtn = ui.confirmButton(tr("Reset to template", "Сбросить к шаблону", "Скинути до шаблону", "重置为模板"), tr("Tap again to reset", "Ещё раз — сбросить",
            "Ще раз — скинути", "再点一次以重置")) {
            onBeforeReset?.invoke()
            all.reset(cur)
            commit()
        }
        root.addView(ui.row(ui.ghost(tr("Rename", "Переименовать", "Перейменувати", "重命名"), Ui.TEXT) {
            form = FORM_RENAME
            refresh()
        }, resetBtn))
        val third = arrayListOf<View>(ui.ghost(tr("Export / import", "Экспорт / импорт", "Експорт / імпорт", "导出 / 导入"), Ui.TEXT) {
            form = FORM_SHARE
            refresh()
        })
        if (!all.isBuiltIn(cur)) {
            third += ui.confirmButton(tr("Delete layout", "Удалить раскладку", "Видалити розкладку", "删除布局"), tr("Tap again to delete", "Ещё раз — удалить", "Ще раз — видалити", "再点一次以删除")) {
                all.remove(cur.id)
                commit()
            }
        }
        root.addView(ui.row(*third.toTypedArray()))
        if (onEdit == null && !inEditor) {
            root.addView(ui.body(tr("Controls are moved, added and restyled in the game: gear → \"Edit layout\". " +
                "\"Reset\" returns the layout to the template it started from.",
                "Элементы двигаются, добавляются и оформляются в игре: шестерёнка → «Изменить раскладку». " +
                "«Сбросить» возвращает раскладку к шаблону, с которого она начиналась.",
                "Елементи рухаються, додаються й оформлюються в грі: шестерня → «Змінити розкладку». «Скинути» повертає " +
                "розкладку до шаблону, з якого вона починалася.", "控件的移动、添加和样式调整在游戏内进行：齿轮 → “编辑布局”。“重置”会将布局恢复为其初始模板。"), Ui.DIM, 12f))
        }
    }

    private fun buildRename(cur: ControlProfile) {
        root.addView(ui.label(tr("Name", "Название", "Назва", "名称")))
        val name = ui.input(cur.name, mono = false)
        root.addView(name)
        root.addView(ui.row(
            ui.ghost(tr("Cancel", "Отмена", "Скасувати", "取消"), Ui.MUTED) {
                form = FORM_NONE
                refresh()
            },
            ui.ghost(tr("Save", "Сохранить", "Зберегти", "保存"), Ui.ACCENT) {
                name.text.toString().trim().takeIf { it.isNotEmpty() }?.let { cur.name = it }
                form = FORM_NONE
                commit()
            },
        ))
    }

    private fun buildShare(all: ControlProfiles, cur: ControlProfile) {
        root.addView(ui.divider())
        root.addView(ui.label(tr("Export / import", "Экспорт / импорт", "Експорт / імпорт", "导出 / 导入"), Ui.TEXT, 14f, top = 2))
        root.addView(ui.body(tr("A layout is JSON text: copy it to share or to paste into another game. An imported layout is " +
            "added to the list; nothing is replaced.",
            "Раскладка — текст JSON: скопируйте, чтобы поделиться или вставить в другой игре. Импортированная раскладка " +
            "добавляется в список, ничего не заменяя.",
            "Розкладка — текст JSON: скопіюйте, щоб поділитися або вставити в іншій грі. Імпортована розкладка додається " +
            "до списку, нічого не замінюючи.", "布局是 JSON 文本：可复制分享，或粘贴到其他游戏中。导入的布局会添加到列表，不会替换任何内容。"), Ui.MUTED, 12f))
        root.addView(ui.row(
            ui.ghost(tr("Copy \"${cur.name}\"", "Скопировать «${cur.name}»", "Скопіювати «${cur.name}»", "复制“${cur.name}”"), Ui.ACCENT) {
                ControlStore.copyToClipboard(activity, all, cur)
                Toast.makeText(activity, tr("Layout copied as JSON", "Раскладка скопирована как JSON", "Розкладку скопійовано як JSON", "布局已复制为 JSON"), Toast.LENGTH_SHORT).show()
            },
            ui.ghost(tr("Paste from clipboard", "Вставить из буфера", "Вставити з буфера", "从剪贴板粘贴"), Ui.TEXT) { importText(ControlStore.clipboardText(activity)) },
        ))
        if (onExportFile != null || onImportFile != null) {
            val files = ArrayList<View>()
            if (onExportFile != null) files += ui.ghost(tr("Save to a file…", "Сохранить в файл…", "Зберегти у файл…", "保存到文件…"), Ui.TEXT) {
                val safe = cur.name.replace(Regex("[^\\p{L}\\p{N} _-]"), "_").trim().ifEmpty { "layout" }
                onExportFile.invoke("$safe.machlator-layout.json", all.exportText(cur))
            }
            if (onImportFile != null) files += ui.ghost(tr("Load from a file…", "Загрузить из файла…", "Завантажити з файлу…", "从文件加载…"), Ui.TEXT) { onImportFile.invoke() }
            root.addView(ui.row(*files.toTypedArray()))
        } else {
            root.addView(ui.body(tr("Saving to a file and loading from one: in the launcher, on the game's screen.",
                "Сохранение в файл и загрузка из файла — в лаунчере, на экране игры.",
                "Збереження у файл і завантаження з файлу — у лаунчері, на екрані гри.", "保存到文件和从文件加载：在启动器中该游戏的页面上操作。"), Ui.DIM, 12f))
        }
        val back = ui.ghost(tr("Back", "Назад", "Назад", "返回"), Ui.MUTED) {
            form = FORM_NONE
            refresh()
        }
        root.addView(back, ui.full(back, 8))
    }

    // Keyboard and mouse first: that is how Mac games are played, and its list has the Strategy and FPS templates
    // (with the gamepad kind preselected they were not to be found).
    private var addType = ControlProfile.Type.KBM
    private var addTemplate = 0

    private fun buildAdd(all: ControlProfiles, cur: ControlProfile) {
        root.addView(ui.divider())
        root.addView(ui.label(tr("New layout", "Новая раскладка", "Нова розкладка", "新建布局"), Ui.TEXT, 14f, top = 2))
        val name = ui.input("", mono = false).apply { hint = tr("Name", "Название", "Назва", "名称") }
        root.addView(name)
        root.addView(ui.label(tr("Kind", "Тип", "Тип", "类型")))
        val types = listOf(ControlProfile.Type.GAMEPAD, ControlProfile.Type.KBM)
        // What a layout of the chosen kind can start from: (label, template id; "" = a copy of the current layout).
        fun templates(): List<Pair<String, String>> {
            val list = ArrayList<Pair<String, String>>()
            for ((id, label) in ControlTemplates.choices(addType, GameLibrary.current?.profileId ?: "")) list += label to id
            if (cur.type == addType) list += tr("Copy of \"${cur.name}\"", "Копия «${cur.name}»", "Копія «${cur.name}»", "“${cur.name}”的副本") to ""
            list += tr("Empty: only the service buttons", "Пустая: только служебные кнопки", "Порожня: лише службові кнопки", "空白：仅保留服务按钮") to ControlTemplates.EMPTY
            return list
        }
        lateinit var setTemplates: (List<String>, Int) -> Unit
        root.addView(ui.segmented(listOf(tr("Gamepad", "Геймпад", "Геймпад", "手柄"), tr("Keyboard and mouse", "Клавиатура и мышь", "Клавіатура і миша", "键盘和鼠标")),
            types.indexOf(addType)) { i ->
            addType = types[i]
            addTemplate = 0
            setTemplates(templates().map { it.first }, 0)
        }.first)
        root.addView(ui.label(tr("Start from", "Основа", "Основа", "基于")))
        addTemplate = addTemplate.coerceIn(0, templates().size - 1)
        val (sel, set) = ui.select(templates().map { it.first }, addTemplate) { i -> addTemplate = i }
        setTemplates = set
        root.addView(sel)
        root.addView(ui.row(
            ui.ghost(tr("Cancel", "Отмена", "Скасувати", "取消"), Ui.MUTED) {
                form = FORM_NONE
                refresh()
            },
            ui.ghost(tr("Create", "Создать", "Створити", "创建"), Ui.ACCENT) {
                val template = templates()[addTemplate.coerceIn(0, templates().size - 1)].second
                val title = name.text.toString().trim().ifEmpty {
                    tr("Layout ${all.profiles.size + 1}", "Раскладка ${all.profiles.size + 1}", "Розкладка ${all.profiles.size + 1}", "布局 ${all.profiles.size + 1}")
                }
                val p = if (template.isEmpty()) all.duplicate(cur, title) else all.add(title, addType, template)
                all.select(p.id)
                form = FORM_NONE
                commit()
            },
        ))
    }

    init {
        refresh()
    }
}
