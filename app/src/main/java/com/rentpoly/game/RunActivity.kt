package com.rentpoly.game

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.rentpoly.game.databinding.ActivityRunBinding
import com.rentpoly.game.databinding.DialogShopBinding
import com.rentpoly.game.databinding.ItemOfferBinding
import com.rentpoly.game.model.Category
import com.rentpoly.game.model.Content
import com.rentpoly.game.model.OfferKind
import com.rentpoly.game.model.Perk
import com.rentpoly.game.model.Phase
import com.rentpoly.game.model.Run
import com.rentpoly.game.model.RunEvent
import com.rentpoly.game.model.RunSave
import com.rentpoly.game.model.Tile
import com.rentpoly.game.model.TileKind
import com.rentpoly.game.ui.Sfx
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The run screen. The engine emits events; this class plays them — dice,
 * hops, floating money, cards — then reads the phase and shows the matching
 * controls or dialog. Every step is saved, so closing the app mid-run is safe.
 */
class RunActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONTINUE = "continue"
        const val PREFS = "rentpoly"
        const val KEY_RUN = "run"
        const val KEY_BEST_SEASON = "best_season"
        const val KEY_BEST_RENT = "best_rent"
        private const val KEY_SOUND = "sound"

        private val GOLD = Color.parseColor("#FFD54F")
        private val GREEN = Color.parseColor("#69F0AE")
        private val RED = Color.parseColor("#FF6E6E")
        private val WHITE = Color.parseColor("#FFFFFF")

        fun hasSave(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY_RUN)
    }

    private lateinit var binding: ActivityRunBinding
    private lateinit var run: Run
    private lateinit var sfx: Sfx
    private val toolSlots = ArrayList<TextView>()
    private val foodSlots = ArrayList<TextView>()
    private var pumping = false
    private var dialogOpen = false
    private var shopDialog: Dialog? = null
    private var shownMoney = 0L
    private var moneyAnimator: ValueAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRunBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sfx = Sfx(this)
        sfx.enabled = prefs().getBoolean(KEY_SOUND, true)

        val restored = if (intent.getBooleanExtra(EXTRA_CONTINUE, false)) loadRun() else null
        run = restored ?: Run.newRun()
        binding.board.run = run
        binding.board.onTileTapped = { showTile(it) }
        binding.board.onHop = { sfx.play(Sfx.Sound.HOP, 0.6f, 0.95f + (Math.random() * 0.1).toFloat()) }
        buildSlots()

        binding.buttonMain.setOnClickListener { sfx.tap(12); onMain() }
        binding.buttonSecondary.setOnClickListener { sfx.tap(12); onSecondary() }
        binding.buttonMenu.setOnClickListener { showMenu() }

        shownMoney = run.money
        refresh()
        pump()
    }

    override fun onDestroy() {
        super.onDestroy()
        shopDialog?.dismiss()
        sfx.release()
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun saveRun() {
        val e = prefs().edit()
        if (run.phase is Phase.Over) e.remove(KEY_RUN) else e.putString(KEY_RUN, RunSave.toJson(run))
        val bestSeason = prefs().getInt(KEY_BEST_SEASON, 0)
        val cleared = if ((run.phase as? Phase.Over)?.won == true) run.season else run.season - 1
        if (cleared > bestSeason) e.putInt(KEY_BEST_SEASON, cleared)
        if (run.totalRent > prefs().getLong(KEY_BEST_RENT, 0)) e.putLong(KEY_BEST_RENT, run.totalRent)
        e.apply()
    }

    private fun loadRun(): Run? = prefs().getString(KEY_RUN, null)?.let { RunSave.fromJson(it) }

    // ------------------------------------------------------------ event pump

    private fun pump() {
        if (pumping) return
        pumping = true
        refresh()
        lifecycleScope.launch {
            try {
                while (run.events.isNotEmpty()) play(run.events.removeFirst())
            } finally {
                pumping = false
                refresh()
                saveRun()
                handlePhase()
            }
        }
    }

    private suspend fun play(e: RunEvent) {
        val board = binding.board
        when (e) {
            is RunEvent.Rolled -> {
                sfx.play(Sfx.Sound.DICE)
                sfx.tap(30)
                await { done -> board.animateDice(e.dice, done) }
                if (e.dice.size == 2 && e.dice[0] == e.dice[1]) {
                    board.floatCentre("Дубль!", GOLD)
                    sfx.play(Sfx.Sound.CARD, 0.6f, 1.3f)
                }
            }
            is RunEvent.Moved -> {
                board.highlightTile = -1
                await { done -> board.animateWalk(e.from, e.steps, done) }
            }
            is RunEvent.Jumped -> {
                sfx.play(Sfx.Sound.JAIL, 0.7f)
                board.placeToken(e.to)
                board.glow(e.to, GOLD)
                delay(350)
            }
            is RunEvent.Gained -> {
                sfx.play(Sfx.Sound.CASH, 0.8f)
                board.floatAtToken("+${e.amount} ₽ · ${e.why}", GREEN)
                animateMoney()
                delay(350)
            }
            is RunEvent.Paid -> {
                sfx.play(Sfx.Sound.PAY, 0.8f)
                board.floatAtToken("−${e.amount} ₽ · ${e.why}", RED)
                animateMoney()
                delay(300)
            }
            is RunEvent.Tenants -> {
                val txt = if (e.delta > 0) "+${e.delta} 👤" else "${e.delta} 👤"
                board.floatAt(e.tile, txt, if (e.delta > 0) GREEN else RED)
                board.invalidate()
                delay(60)
            }
            is RunEvent.Income -> {
                for ((tile, v) in e.perTile) {
                    board.floatAt(tile, "+$v", GOLD)
                    sfx.play(Sfx.Sound.HOP, 0.45f, 1.5f)
                    delay(if (e.perTile.size > 8) 45 else 80)
                }
                delay(120)
                val mult = if (e.mult > 1.05) "  ×${String.format("%.1f", e.mult)}" else ""
                board.floatCentre("+${e.total} ₽$mult", GOLD)
                sfx.play(Sfx.Sound.CASH)
                sfx.tap(25)
                animateMoney()
                refreshSeason()
                delay(550)
            }
            is RunEvent.Bought -> {
                sfx.play(Sfx.Sound.BUY)
                sfx.tap(20)
                board.glow(e.tile, GOLD)
                board.invalidate()
                delay(300)
            }
            is RunEvent.Card -> {
                sfx.play(Sfx.Sound.CARD)
                sfx.tap(20)
                dialog("❓ ${e.title}", e.text, "Дальше")
            }
            is RunEvent.Text -> {
                board.statusText = e.text
                refreshLog()
            }
            is RunEvent.Upgraded -> {
                sfx.play(Sfx.Sound.BUILD)
                sfx.tap(20)
                board.glow(e.tile, GOLD)
                board.floatAt(e.tile, "уровень ${e.level}", GOLD)
                board.invalidate()
                delay(300)
            }
            is RunEvent.CasinoResult -> {
                sfx.play(if (e.won) Sfx.Sound.WIN else Sfx.Sound.LOSE, 0.8f)
                board.floatCentre(if (e.won) "+${e.amount} ₽" else "−${e.amount} ₽", if (e.won) GREEN else RED)
                animateMoney()
                delay(500)
            }
            is RunEvent.SeasonCleared -> { sfx.play(Sfx.Sound.WIN); sfx.tap(60); animateMoney(); delay(300) }
            is RunEvent.Bankrupt -> { sfx.play(Sfx.Sound.LOSE); sfx.tap(80); delay(300) }
            is RunEvent.Won -> { sfx.play(Sfx.Sound.WIN); sfx.tap(120) }
            is RunEvent.SeasonStarted -> {
                refreshSeason()
                if (e.season > 1) {
                    sfx.play(Sfx.Sound.TURN)
                    val d = e.disaster?.let { Content.disaster(it) }
                    val body = "Цель сезона: ${e.quota} ₽ за ${run.rollsLeft} ходов." + (if (d != null) "\n\n${d.icon} ${d.name}: ${d.text}." else "")
                    dialog("Сезон ${e.season}", body, "Поехали")
                }
            }
            RunEvent.ShopOpened -> Unit
            is RunEvent.ToolGained -> { sfx.play(Sfx.Sound.BUY); refreshSlots() }
            is RunEvent.FoodGained -> { sfx.play(Sfx.Sound.CARD, 0.7f); refreshSlots() }
            is RunEvent.FoodUsed -> { sfx.play(Sfx.Sound.CARD, 0.8f, 1.2f); refreshSlots() }
        }
    }

    private suspend fun await(start: (() -> Unit) -> Unit) =
        suspendCancellableCoroutine<Unit> { cont -> start { if (cont.isActive) cont.resume(Unit) } }

    private suspend fun dialog(title: String, message: String, button: String) {
        val done = CompletableDeferred<Unit>()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(button) { _, _ -> done.complete(Unit) }
            .show()
        done.await()
    }

    // ------------------------------------------------------------ phase-driven dialogs

    private fun handlePhase() {
        if (dialogOpen) return
        when (val ph = run.phase) {
            is Phase.PickNumber -> showPickNumber(ph.max)
            Phase.Casino -> showCasino()
            is Phase.Shop -> showShop()
            is Phase.ChooseTarget -> showChooseTarget(ph)
            is Phase.SeasonEnd -> showSeasonEnd(ph.cleared)
            is Phase.Over -> showOver(ph.won)
            is Phase.Buy -> binding.board.highlightTile = ph.tile
            Phase.Roll -> binding.board.highlightTile = -1
        }
    }

    private fun open(): Boolean {
        if (dialogOpen) return false
        dialogOpen = true
        return true
    }

    private fun closed() {
        dialogOpen = false
        pump()
    }

    private fun showPickNumber(max: Int) {
        if (!open()) return
        val items = (1..max).map { "$it" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("🍩 Пончик: сколько выпадет?")
            .setItems(items) { _, which -> run.pickNumber(which + 1); closed() }
            .setCancelable(false)
            .show()
    }

    private fun showCasino() {
        if (!open()) return
        val q = run.money / 4
        val h = run.money / 2
        val win = if (run.has("lucky")) "×3" else "×2"
        AlertDialog.Builder(this)
            .setTitle("🎰 Казино")
            .setMessage("Кубик 4–6 — ставка возвращается $win. Кубик 1–3 — ставка сгорает.")
            .setCancelable(false)
            .setPositiveButton("Ставлю $q ₽") { _, _ -> run.casinoBet(25); closed() }
            .setNeutralButton("Ставлю $h ₽") { _, _ -> run.casinoBet(50); closed() }
            .setNegativeButton("Не играю") { _, _ -> run.casinoSkip(); closed() }
            .show()
    }

    private fun showChooseTarget(ph: Phase.ChooseTarget) {
        if (!open()) return
        val blueprint = ph.what == "blueprint"
        val candidates = run.ownedTiles.filter { !blueprint || it.level < 3 }
        val labels = candidates.map { t ->
            val d = t.def!!
            if (blueprint) "${d.cat.icon} ${d.name} · ур. ${t.level} → ${t.level + 1} · ${run.blueprintPriceFor(t)} ₽"
            else "${d.cat.icon} ${d.name} · ${t.tenants}/${run.capOf(t)} 👤"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(if (blueprint) "📐 Чертёж: какой дом?" else "🍔 Бургер: в какой дом?")
            .setItems(labels) { _, which ->
                val t = candidates[which]
                if (blueprint && run.money < run.blueprintPriceFor(t)) {
                    run.cancelTarget()
                    closed()
                    AlertDialog.Builder(this).setMessage("Не хватает денег на этот чертёж.").setPositiveButton("OK", null).show()
                } else {
                    run.chooseTarget(t.index)
                    closed()
                }
            }
            .setNegativeButton("Отмена") { _, _ -> run.cancelTarget(); closed() }
            .setCancelable(false)
            .show()
    }

    private fun showSeasonEnd(cleared: Boolean) {
        if (!open()) return
        val title = if (cleared) "✅ Сезон ${run.season} пройден!" else "💀 Банкротство"
        val body = if (cleared) "Аренды собрано: ${run.earned} из ${run.quota} ₽.\nВ кошельке: ${run.money} ₽."
        else "Аренды собрано: ${run.earned} из ${run.quota} ₽.\nГород не вытянул квоту сезона ${run.season}."
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(body)
            .setCancelable(false)
            .setPositiveButton(if (cleared) "На Рынок" else "Дальше") { _, _ -> run.proceed(); closed() }
            .show()
    }

    private fun showOver(won: Boolean) {
        if (!open()) return
        val seasonsCleared = if (won) run.season else run.season - 1
        val stats = "Сезонов пройдено: $seasonsCleared\nВсего аренды: ${run.totalRent} ₽\nДомов: ${run.ownedTiles.size}, инструментов: ${run.tools.size}"
        val b = AlertDialog.Builder(this)
            .setTitle(if (won) "👑 Миллиардер!" else "Забег окончен")
            .setMessage((if (won) "Восемь сезонов позади. Город — твой.\n\n" else "") + stats)
            .setCancelable(false)
            .setNegativeButton("В меню") { _, _ -> dialogOpen = false; finish() }
        if (won) b.setPositiveButton("Играть дальше") { _, _ -> run.continueEndless(); closed() }
        b.show()
    }

    // ------------------------------------------------------------ shop

    private fun showShop() {
        if (!open()) return
        val sb = DialogShopBinding.inflate(LayoutInflater.from(this))
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.setContentView(sb.root)
        d.setCancelable(false)
        shopDialog = d
        fun rebuild() {
            val ph = run.phase
            if (ph !is Phase.Shop) return
            sb.shopTitle.text = if (ph.midSeason) "🛒 Рынок (до конца сезона)" else "🛒 Рынок"
            sb.shopMoney.text = "${run.money} ₽"
            sb.shopOffers.removeAllViews()
            for ((i, o) in run.offers.withIndex()) {
                val ib = ItemOfferBinding.inflate(LayoutInflater.from(this), sb.shopOffers, false)
                when (o.kind) {
                    OfferKind.TOOL -> {
                        val t = Content.tool(o.id)
                        ib.offerIcon.text = t.icon
                        ib.offerName.text = "${t.name} · ${t.rarity.title}"
                        ib.offerText.text = t.text
                        val full = run.tools.size >= Content.TOOL_SLOTS
                        ib.offerBuy.text = if (o.sold) "Куплено" else if (full) "Нет слота" else "${o.price} ₽"
                        ib.offerBuy.isEnabled = !o.sold && !full && run.money >= o.price
                    }
                    OfferKind.FOOD -> {
                        val f = Content.food(o.id)
                        ib.offerIcon.text = f.icon
                        ib.offerName.text = f.name
                        ib.offerText.text = f.text
                        val full = run.foods.size >= Content.FOOD_SLOTS
                        ib.offerBuy.text = if (o.sold) "Куплено" else if (full) "Нет слота" else "${o.price} ₽"
                        ib.offerBuy.isEnabled = !o.sold && !full && run.money >= o.price
                    }
                    OfferKind.BLUEPRINT -> {
                        ib.offerIcon.text = "📐"
                        ib.offerName.text = "Чертёж"
                        val cheapest = run.ownedTiles.filter { it.level < 3 }.minOfOrNull { run.blueprintPriceFor(it) }
                        ib.offerText.text = "Улучшает один дом: ур. 1 — +2 жильца, ур. 2 — аренда ×1.5, ур. 3 — аренда ×2 и +2 жильца. " +
                            (if (cheapest == null) "Нет домов для улучшения." else "От $cheapest ₽.")
                        ib.offerBuy.text = if (o.sold) "Куплено" else "Выбрать"
                        ib.offerBuy.isEnabled = !o.sold && cheapest != null && run.money >= cheapest
                    }
                }
                ib.offerBuy.setOnClickListener {
                    sfx.tap(12)
                    run.buyOffer(i)
                    if (run.phase is Phase.ChooseTarget) {
                        d.dismiss()
                        shopDialog = null
                        closed()
                    } else {
                        sfx.play(Sfx.Sound.BUY, 0.8f)
                        run.events.clear()
                        refreshSlots()
                        rebuild()
                    }
                }
                sb.shopOffers.addView(ib.root)
            }
            sb.shopTools.removeAllViews()
            sb.shopToolsTitle.text = "Твои инструменты (${run.tools.size}/${Content.TOOL_SLOTS})"
            for ((i, id) in run.tools.withIndex()) {
                val t = Content.tool(id)
                val ib = ItemOfferBinding.inflate(LayoutInflater.from(this), sb.shopTools, false)
                ib.offerIcon.text = t.icon
                ib.offerName.text = t.name
                ib.offerText.text = t.text
                ib.offerBuy.text = "Продать +${t.rarity.price / 2}"
                ib.offerBuy.setOnClickListener { run.sellTool(i); run.events.clear(); sfx.play(Sfx.Sound.CASH, 0.7f); refreshSlots(); rebuild() }
                sb.shopTools.addView(ib.root)
            }
            val rp = run.rerollPrice()
            sb.shopReroll.text = if (rp == 0L) "Реролл бесплатно" else "Реролл $rp ₽"
            sb.shopReroll.isEnabled = run.money >= rp
            refreshMoneyNow()
        }
        sb.shopReroll.setOnClickListener { sfx.tap(12); run.reroll(); run.events.clear(); sfx.play(Sfx.Sound.CARD, 0.8f); rebuild() }
        sb.shopDone.setOnClickListener {
            sfx.tap(12)
            run.leaveShop()
            d.dismiss()
            shopDialog = null
            closed()
        }
        rebuild()
        d.show()
    }

    // ------------------------------------------------------------ controls

    private fun onMain() {
        if (pumping || dialogOpen) return
        when (run.phase) {
            Phase.Roll -> run.roll()
            is Phase.Buy -> if (run.money >= (run.phase as Phase.Buy).price) run.buy() else return
            else -> return
        }
        pump()
    }

    private fun onSecondary() {
        if (pumping || dialogOpen) return
        if (run.phase is Phase.Buy) { run.skipBuy(); pump() }
    }

    private fun refresh() {
        val ph = run.phase
        binding.buttonSecondary.visibility = View.GONE
        when (ph) {
            Phase.Roll -> {
                binding.buttonMain.text = if (run.donutArmed) "🍩 Выбрать число" else "🎲 Бросить"
                binding.buttonMain.isEnabled = !pumping
            }
            is Phase.Buy -> {
                val t = run.tiles[ph.tile]
                binding.buttonMain.text = "Купить «${t.def?.name}» за ${ph.price} ₽"
                binding.buttonMain.isEnabled = !pumping && run.money >= ph.price
                binding.buttonSecondary.visibility = View.VISIBLE
                binding.buttonSecondary.isEnabled = !pumping
            }
            is Phase.Shop -> { binding.buttonMain.text = "Рынок…"; binding.buttonMain.isEnabled = false }
            is Phase.Over -> { binding.buttonMain.text = "Забег окончен"; binding.buttonMain.isEnabled = false }
            else -> { binding.buttonMain.text = "…"; binding.buttonMain.isEnabled = false }
        }
        refreshSeason()
        refreshMoneyNow()
        refreshSlots()
        refreshLog()
        binding.board.invalidate()
    }

    private fun refreshSeason() {
        val d = run.disaster?.let { Content.disaster(it) }
        binding.textSeason.text = "Сезон ${run.season}" + (if (d != null) " · ${d.icon} ${d.name}" else "")
        binding.textTarget.text = "Цель ${run.quota} ₽ · собрано ${run.earned} ₽" + (if (run.nextIncomeMult > 1.0) " · следующий доход ×${run.nextIncomeMult.toInt()}" else "")
        binding.progressQuota.progress = (1000.0 * run.earned / run.quota).toInt().coerceIn(0, 1000)
        binding.textRolls.text = "Ходов: ${run.rollsLeft}"
    }

    private fun refreshMoneyNow() {
        moneyAnimator?.cancel()
        shownMoney = run.money
        binding.textMoney.text = "${run.money} ₽"
    }

    private fun animateMoney() {
        moneyAnimator?.cancel()
        val from = shownMoney
        val to = run.money
        if (from == to) return
        moneyAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 500
            addUpdateListener {
                val f = it.animatedValue as Float
                shownMoney = from + ((to - from) * f).toLong()
                binding.textMoney.text = "$shownMoney ₽"
            }
            start()
        }
    }

    private fun refreshLog() {
        binding.textLog.text = run.log.takeLast(3).joinToString("\n")
    }

    // ------------------------------------------------------------ slots

    private fun slotView(): TextView = TextView(this).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#F2E9CF"))
        textSize = 10f
        maxLines = 2
        setPadding(4, 10, 4, 10)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(3, 0, 3, 0) }
    }

    private fun buildSlots() {
        binding.toolsRow.removeAllViews()
        binding.foodsRow.removeAllViews()
        toolSlots.clear()
        foodSlots.clear()
        repeat(Content.TOOL_SLOTS) { i ->
            val v = slotView()
            v.setOnClickListener { showToolSlot(i) }
            binding.toolsRow.addView(v)
            toolSlots += v
        }
        repeat(Content.FOOD_SLOTS) { i ->
            val v = slotView()
            v.setOnClickListener { showFoodSlot(i) }
            binding.foodsRow.addView(v)
            foodSlots += v
        }
        refreshSlots()
    }

    private fun slotLabel(icon: String, name: String): CharSequence {
        val s = SpannableString("$icon\n$name")
        s.setSpan(RelativeSizeSpan(2.2f), 0, icon.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return s
    }

    private fun slotBackground(filled: Boolean, accent: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = 22f
        setColor(if (filled) Color.parseColor("#0F2A1F") else Color.parseColor("#12332A"))
        if (filled) setStroke(3, accent) else setStroke(2, Color.parseColor("#3E6B55"), 10f, 8f)
    }

    private fun refreshSlots() {
        for ((i, v) in toolSlots.withIndex()) {
            val id = run.tools.getOrNull(i)
            if (id == null) {
                v.text = slotLabel("＋", "инструмент")
                v.alpha = 0.5f
                v.background = slotBackground(false, 0)
            } else {
                val t = Content.tool(id)
                v.text = slotLabel(t.icon, t.name)
                v.alpha = 1f
                v.background = slotBackground(true, when (t.rarity.ordinal) { 0 -> Color.parseColor("#3E6B55"); 1 -> Color.parseColor("#4FC3F7"); else -> GOLD })
            }
        }
        for ((i, v) in foodSlots.withIndex()) {
            val id = run.foods.getOrNull(i)
            if (id == null) {
                v.text = slotLabel("＋", "еда")
                v.alpha = 0.5f
                v.background = slotBackground(false, 0)
            } else {
                val f = Content.food(id)
                v.text = slotLabel(f.icon, f.name)
                v.alpha = 1f
                v.background = slotBackground(true, Color.parseColor("#FF8A65"))
            }
        }
    }

    private fun showToolSlot(i: Int) {
        val id = run.tools.getOrNull(i)
        if (id == null) {
            AlertDialog.Builder(this).setTitle("Пустой слот").setMessage("Инструменты продаются на Рынке после каждого сезона. Всего слотов: ${Content.TOOL_SLOTS}.").setPositiveButton("OK", null).show()
            return
        }
        val t = Content.tool(id)
        val b = AlertDialog.Builder(this).setTitle("${t.icon} ${t.name}").setMessage("${t.text}.\n\nРедкость: ${t.rarity.title}.")
        if (!pumping && !dialogOpen && run.phase == Phase.Roll) {
            b.setNeutralButton("Продать за ${t.rarity.price / 2} ₽") { _, _ -> run.sellTool(i); pump() }
        }
        b.setPositiveButton("OK", null).show()
    }

    private fun showFoodSlot(i: Int) {
        val id = run.foods.getOrNull(i)
        if (id == null) {
            AlertDialog.Builder(this).setTitle("Пустой слот").setMessage("Еда — разовые эффекты, продаётся на Рынке. Слотов: ${Content.FOOD_SLOTS}.").setPositiveButton("OK", null).show()
            return
        }
        val f = Content.food(id)
        val b = AlertDialog.Builder(this).setTitle("${f.icon} ${f.name}").setMessage("${f.text}.")
        if (!pumping && !dialogOpen && run.phase == Phase.Roll) {
            b.setPositiveButton("Съесть") { _, _ -> run.useFood(i); pump() }
            b.setNegativeButton("Позже", null)
        } else b.setPositiveButton("OK", null)
        b.show()
    }

    // ------------------------------------------------------------ tile info

    private fun showTile(index: Int) {
        val t = run.tiles[index]
        val d = t.def
        val sb = StringBuilder()
        val title: String
        if (t.kind == TileKind.PROPERTY && d != null) {
            title = "${d.cat.icon} ${d.name}"
            sb.append("Категория: ${d.cat.title}\n")
            if (d.perk != Perk.NONE) sb.append("Особенность: ${d.perk.text}\n")
            if (t.owned) {
                sb.append("Уровень: ${t.level} из 3\n")
                sb.append("Жильцов: ${t.tenants} из ${run.capOf(t)}\n")
                sb.append("Аренда: ${fmt(run.rentOf(t))} ₽ с жильца за ход\n")
                val m = run.tileMult(t, -1)
                if (m != 1.0) sb.append("Множитель дома: ×${fmt(m)}\n")
                sb.append("Сейчас приносит: ${fmt(run.rentOf(t) * t.tenants * m)} ₽ за ход")
            } else {
                sb.append("Цена: ${run.priceFor(t)} ₽\n")
                sb.append("Базовая аренда: ${d.rent} ₽ с жильца\nВместимость: ${d.cap} жильцов")
            }
        } else {
            val (n, txt) = when (t.kind) {
                TileKind.START -> "➡️ Старт" to "Проход или попадание: +${20 + 10 * run.season} ₽ (растёт с сезоном)."
                TileKind.MARKET -> "🛒 Рынок" to "Попал — магазин открывается прямо посреди сезона."
                TileKind.CASINO -> "🎰 Казино" to "Поставь четверть или половину кошелька: 4–6 на кубике удваивает ставку, 1–3 сжигает."
                TileKind.TAX -> "🏛️ Налоговая" to "Минус 10 % денег. Страховка защищает."
                TileKind.CHANCE -> "❓ Шанс" to "Случайная карта: от наследства до прорыва трубы."
                TileKind.INSPECT -> "🕵️ Проверка" to "Каждый твой дом без улучшений теряет жильца. Страховка защищает."
                else -> "🎉 Фестиваль" to "+2 жильца во все твои дома."
            }
            title = n
            sb.append(txt)
        }
        val b = AlertDialog.Builder(this).setTitle(title).setMessage(sb.toString())
        val ph = run.phase
        if (ph is Phase.Buy && ph.tile == index && !pumping && !dialogOpen && run.money >= ph.price) {
            b.setPositiveButton("Купить за ${ph.price} ₽") { _, _ -> run.buy(); pump() }
            b.setNegativeButton("Закрыть", null)
        } else b.setPositiveButton("OK", null)
        b.show()
    }

    private fun fmt(v: Double): String = if (v == Math.floor(v)) v.toLong().toString() else String.format("%.1f", v)

    // ------------------------------------------------------------ menu

    private fun showMenu() {
        val soundLabel = if (sfx.enabled) "Звук: вкл" else "Звук: выкл"
        AlertDialog.Builder(this)
            .setTitle("Сезон ${run.season} · город даёт ~${run.projectedIncome()} ₽/ход")
            .setItems(arrayOf("Как играть", soundLabel, "Сдаться и выйти", "Продолжить")) { _, which ->
                when (which) {
                    0 -> AlertDialog.Builder(this).setTitle("Как играть").setMessage(Help.TEXT).setPositiveButton("Понятно", null).show()
                    1 -> {
                        sfx.enabled = !sfx.enabled
                        prefs().edit().putBoolean(KEY_SOUND, sfx.enabled).apply()
                        if (sfx.enabled) sfx.play(Sfx.Sound.TURN, 0.8f)
                    }
                    2 -> AlertDialog.Builder(this).setTitle("Сдаться?").setMessage("Забег будет удалён.")
                        .setPositiveButton("Сдаться") { _, _ -> prefs().edit().remove(KEY_RUN).apply(); finish() }
                        .setNegativeButton("Отмена", null).show()
                }
            }
            .show()
    }
}
