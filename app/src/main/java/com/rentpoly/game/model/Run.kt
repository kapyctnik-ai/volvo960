package com.rentpoly.game.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.random.Random

/** One square of this run's board. Properties carry the live numbers; the rest only have a kind. */
class Tile(val index: Int, val kind: TileKind, val def: PropertyDef?) {
    var owned = false
    var tenants = 0
    var level = 0
    var boughtSeason = -1
    val isProperty get() = kind == TileKind.PROPERTY
}

/** What the player must do next. The screen renders exactly one of these. */
sealed class Phase {
    object Roll : Phase()
    /** A donut is armed: choose the number to roll. */
    data class PickNumber(val max: Int) : Phase()
    data class Buy(val tile: Int, val price: Long) : Phase()
    object Casino : Phase()
    data class Shop(val midSeason: Boolean) : Phase()
    /** Pick one of your properties: [what] is "burger" (ref = food slot) or "blueprint" (ref = offer index). */
    data class ChooseTarget(val what: String, val ref: Int) : Phase()
    data class SeasonEnd(val cleared: Boolean) : Phase()
    data class Over(val won: Boolean) : Phase()
}

sealed class RunEvent {
    data class Rolled(val dice: List<Int>) : RunEvent()
    data class Moved(val from: Int, val to: Int, val steps: Int) : RunEvent()
    data class Jumped(val to: Int) : RunEvent()
    data class Gained(val amount: Long, val why: String) : RunEvent()
    data class Paid(val amount: Long, val why: String) : RunEvent()
    data class Tenants(val tile: Int, val delta: Int) : RunEvent()
    data class Income(val total: Long, val perTile: List<Pair<Int, Long>>, val mult: Double) : RunEvent()
    data class Bought(val tile: Int) : RunEvent()
    data class Card(val title: String, val text: String) : RunEvent()
    data class Text(val text: String) : RunEvent()
    data class Upgraded(val tile: Int, val level: Int) : RunEvent()
    data class CasinoResult(val won: Boolean, val amount: Long) : RunEvent()
    data class SeasonCleared(val season: Int, val earned: Long, val quota: Long, val bonus: Long) : RunEvent()
    data class Bankrupt(val season: Int, val earned: Long, val quota: Long) : RunEvent()
    data class Won(val season: Int) : RunEvent()
    data class SeasonStarted(val season: Int, val quota: Long, val disaster: String?) : RunEvent()
    object ShopOpened : RunEvent()
    data class ToolGained(val id: String) : RunEvent()
    data class FoodGained(val id: String) : RunEvent()
    data class FoodUsed(val id: String) : RunEvent()
}

enum class OfferKind { TOOL, FOOD, BLUEPRINT }

class Offer(val kind: OfferKind, val id: String, val price: Long) {
    var sold = false
}

/**
 * A whole run, rules included. Pure Kotlin, no Android: a bot or a test can
 * drive it exactly like the screen does. Public actions mutate state and push
 * [RunEvent]s; the UI drains them, animates, then reads [phase].
 */
class Run private constructor(val rng: Random) {

    lateinit var tiles: List<Tile>
        private set
    var position = 0
        private set
    var money: Long = Content.START_MONEY
        private set
    var season = 1
        private set
    var earned = 0L
        private set
    var rollsLeft = Content.ROLLS_PER_SEASON
        private set
    var rollsThisSeason = 0
        private set
    var totalRent = 0L
        private set
    val tools = ArrayList<String>()
    val foods = ArrayList<String>()
    var disaster: String? = null
        private set
    var nextIncomeMult = 1.0
        private set
    var donutArmed = false
        private set
    var discountNextBuy = false
        private set
    var rerollCost = 15L
        private set
    var freeRerollUsed = false
        private set
    var offers: List<Offer> = emptyList()
        private set
    var phase: Phase = Phase.Roll
        private set
    var endless = false
        private set
    var lastDice: List<Int> = emptyList()
        private set
    var landedOwn = -1
        private set
    private var marketPending = false

    val events = ArrayDeque<RunEvent>()
    val log = ArrayList<String>()

    val quota: Long get() = Content.quota(season)
    val ownedTiles: List<Tile> get() = tiles.filter { it.owned }
    fun has(tool: String) = tool in tools

    companion object {
        fun newRun(seed: Long = System.currentTimeMillis()): Run {
            val r = Run(Random(seed))
            r.tiles = generateBoard(r.rng)
            r.events += RunEvent.SeasonStarted(1, r.quota, null)
            r.say("Сезон 1. Цель: ${r.quota} ₽ аренды за ${r.rollsLeft} ходов.")
            return r
        }

        /** Rebuilds a run from saved numbers; see [RunSave]. */
        fun restore(
            tiles: List<Tile>, position: Int, money: Long, season: Int, earned: Long, rollsLeft: Int, rollsThisSeason: Int,
            totalRent: Long, tools: List<String>, foods: List<String>, disaster: String?, nextIncomeMult: Double,
            donutArmed: Boolean, discountNextBuy: Boolean, rerollCost: Long, freeRerollUsed: Boolean, offers: List<Offer>,
            phase: Phase, endless: Boolean, lastDice: List<Int>, landedOwn: Int, marketPending: Boolean, log: List<String>,
        ): Run {
            val r = Run(Random(System.currentTimeMillis()))
            r.tiles = tiles; r.position = position; r.money = money; r.season = season; r.earned = earned
            r.rollsLeft = rollsLeft; r.rollsThisSeason = rollsThisSeason; r.totalRent = totalRent
            r.tools += tools; r.foods += foods; r.disaster = disaster; r.nextIncomeMult = nextIncomeMult
            r.donutArmed = donutArmed; r.discountNextBuy = discountNextBuy; r.rerollCost = rerollCost
            r.freeRerollUsed = freeRerollUsed; r.offers = offers; r.phase = phase; r.endless = endless
            r.lastDice = lastDice; r.landedOwn = landedOwn; r.marketPending = marketPending; r.log += log
            return r
        }

        fun generateBoard(rng: Random): List<Tile> {
            val chosen = ArrayList<PropertyDef>()
            for (cat in Category.values()) chosen += Content.properties.filter { it.cat == cat }.shuffled(rng).take(3)
            chosen += Content.properties.filter { it !in chosen }.shuffled(rng).first()
            // Cheap near the start, dear at the far side, with some jitter so runs differ.
            val order = chosen.sortedBy { it.price + rng.nextInt(60) }
            var k = 0
            return Content.layout.mapIndexed { i, kind -> Tile(i, kind, if (kind == TileKind.PROPERTY) order[k++] else null) }
        }
    }

    private fun say(text: String) {
        log += text
        if (log.size > 60) log.removeAt(0)
        events += RunEvent.Text(text)
    }

    // ------------------------------------------------------------ numbers the UI also wants

    fun capOf(t: Tile): Int {
        val d = t.def ?: return 0
        var c = d.cap
        if (t.level >= 1) c += 2
        if (t.level >= 3) c += 2
        if (has("lift")) c += 1
        return c
    }

    fun rentOf(t: Tile): Double {
        val d = t.def ?: return 0.0
        var base = d.rent.toDouble()
        if (t.level >= 2) base *= 1.5
        if (t.level >= 3) base *= 2.0
        var flat = 0.0
        when (d.cat) {
            Category.HOME -> if (has("cat")) flat += 3
            Category.FOOD -> if (has("delivery")) flat += 3
            Category.SHOP -> if (has("showcase")) flat += 3
            Category.FUN -> if (has("poster")) flat += 3
            Category.TRANS -> if (has("subway")) flat += 3
        }
        if (has("inflation")) flat += (season - 1)
        if (has("urbanist")) {
            for (n in listOf(t.index - 1, t.index + 1)) {
                val nb = tiles[(n + Content.BOARD_SIZE) % Content.BOARD_SIZE]
                if (nb.owned) flat += 1
            }
        }
        val sameCat = tiles.filter { it.owned && it !== t && it.def?.cat == d.cat }
        if (d.perk == Perk.HUB) flat += sameCat.size
        flat += tiles.count { it.owned && it.def?.cat == d.cat && it.def.perk == Perk.BOOST }
        return base + flat
    }

    /** Multiplier a particular tile gets this roll. */
    fun tileMult(t: Tile, landed: Int): Double {
        val d = t.def ?: return 1.0
        var m = 1.0
        if (landed == t.index) m *= if (has("sniper")) 3.0 else 2.0
        if (has("fullhouse") && t.tenants >= capOf(t) && t.tenants > 0) m *= 1.5
        if (has("hype") && t.boughtSeason == season) m *= 3.0
        if (has("monopoly") && ownsSide(t.index)) m *= 2.0
        if (has("skyline") && t.level >= 3) m *= 2.0
        if (d.perk == Perk.LUXURY) m *= 2.0
        if (disaster == "blackout" && (d.cat == Category.FUN || d.cat == Category.SHOP)) m *= 0.5
        return m
    }

    fun globalMult(doubles: Boolean): Double {
        var m = nextIncomeMult
        if (doubles) m *= 2.0
        if (has("district")) {
            val sets = Category.values().sumOf { c -> tiles.count { it.owned && it.def?.cat == c } / 3 }
            repeat(sets) { m *= 1.3 }
        }
        if (has("usurer")) m *= 1.5
        if (has("miser")) m *= 1.0 + min(1.0, money / 100 * 0.1)
        if (has("rainbow") && Category.values().all { c -> tiles.any { it.owned && it.def?.cat == c } }) m *= 2.0
        if (disaster == "rights") m *= 0.75
        return m
    }

    /** What the city would pay right now if nothing special happened. */
    fun projectedIncome(): Long {
        val g = globalMult(false)
        return ownedTiles.sumOf { rentOf(it) * it.tenants * tileMult(it, -1) }.let { (it * g).roundToLong() }
    }

    fun priceFor(t: Tile): Long {
        var p = (t.def?.price ?: 0).toDouble()
        if (has("mortgage")) p *= 0.7
        if (discountNextBuy) p *= 0.5
        return p.roundToLong()
    }

    fun blueprintPriceFor(t: Tile): Long {
        var p = Content.blueprintPrice(t.level).toDouble()
        if (has("crane")) p *= 0.5
        return p.roundToLong()
    }

    private fun ownsSide(index: Int): Boolean {
        val side = sideOf(index)
        return tiles.all { !it.isProperty || sideOf(it.index) != side || it.owned }
    }

    private fun sideOf(i: Int) = when { i <= 6 -> 0; i <= 12 -> 1; i <= 18 -> 2; else -> 3 }

    // ------------------------------------------------------------ the turn

    fun roll() {
        check(phase == Phase.Roll)
        if (donutArmed) {
            phase = Phase.PickNumber(if (disaster == "storm") 3 else 6)
            return
        }
        doRoll(null)
    }

    fun pickNumber(n: Int) {
        val ph = phase
        check(ph is Phase.PickNumber)
        donutArmed = false
        doRoll(n.coerceIn(1, ph.max))
    }

    private fun doRoll(forced: Int?) {
        val diceCount = if (has("dice2")) 2 else 1
        val faces = if (disaster == "storm") 3 else 6
        val dice = List(diceCount) { i -> if (i == 0 && forced != null) forced else rng.nextInt(faces) + 1 }
        lastDice = dice
        events += RunEvent.Rolled(dice)
        val doubles = dice.size == 2 && dice[0] == dice[1]
        rollsLeft--
        rollsThisSeason++
        if (has("usurer")) {
            val cut = money * 5 / 100
            if (cut > 0) { money -= cut; events += RunEvent.Paid(cut, "Ростовщик") }
        }
        move(dice.sum())
        arrivals()
        landedOwn = -1
        val tile = tiles[position]
        when (tile.kind) {
            TileKind.PROPERTY -> if (tile.owned) {
                landedOwn = position
                addTenants(tile, if (has("sniper")) 2 else 1)
                if (tile.def?.perk == Perk.MAGNET) for (o in ownedTiles) if (o !== tile) addTenants(o, 1)
                say("${tile.def?.name}: жильцы платят ${if (has("sniper")) "втрое" else "вдвое"}.")
            }
            TileKind.CHANCE -> drawCard()
            TileKind.INSPECT -> if (has("insurance")) say("Проверка: страховка прикрыла.") else {
                var hit = 0
                for (o in ownedTiles) if (o.level == 0 && o.tenants > 0) { addTenants(o, -1); hit++ }
                say(if (hit > 0) "Проверка: $hit домов без ремонта потеряли по жильцу." else "Проверка: придраться не к чему.")
            }
            TileKind.FEST -> { for (o in ownedTiles) addTenants(o, 2); say("Фестиваль: +2 жильца во все дома.") }
            TileKind.START -> if (disaster != "roadworks") gain(20L + 10L * season, "Старт")
            TileKind.TAX -> if (has("insurance")) say("Налог: страховка прикрыла.") else pay(money / 10, "Налог")
            TileKind.MARKET, TileKind.CASINO -> Unit
        }
        if (disaster == "aliens") {
            val victims = ownedTiles.filter { it.tenants > 0 }
            if (victims.isNotEmpty()) { val v = victims.random(rng); addTenants(v, -2); say("Пришельцы забрали жильцов из «${v.def?.name}».") }
        }
        collectIncome(doubles)
        phase = when {
            tile.isProperty && !tile.owned -> Phase.Buy(position, priceFor(tile))
            tile.kind == TileKind.CASINO -> Phase.Casino
            tile.kind == TileKind.MARKET || marketPending -> { marketPending = false; openShop(mid = true) }
            else -> afterAction()
        }
    }

    private fun afterAction(): Phase = if (rollsLeft <= 0) endSeason() else Phase.Roll

    private fun move(steps: Int) {
        val from = position
        val to = (from + steps) % Content.BOARD_SIZE
        position = to
        events += RunEvent.Moved(from, to, steps)
        if (to < from) {
            if (disaster != "roadworks") gain(20L + 10L * season, "Круг")
            if (has("rocket")) for (o in ownedTiles) addTenants(o, 1)
        }
    }

    private fun arrivals() {
        val blizzardSkip = disaster == "blizzard" && rollsThisSeason % 2 == 1
        for (t in ownedTiles) {
            val d = t.def ?: continue
            var n = if (d.perk == Perk.GROWTH) 2 else 1
            if (d.perk == Perk.LUXURY && rollsThisSeason % 2 == 1) n = 0
            if (blizzardSkip) n = 0
            if (n > 0) addTenants(t, n)
        }
        if (has("magnet")) ownedTiles.filter { it.tenants < capOf(it) }.randomOrNull(rng)?.let { addTenants(it, 1) }
    }

    private fun addTenants(t: Tile, n: Int) {
        val before = t.tenants
        t.tenants = (t.tenants + n).coerceIn(0, capOf(t))
        val delta = t.tenants - before
        if (delta != 0) events += RunEvent.Tenants(t.index, delta)
    }

    private fun gain(amount: Long, why: String) {
        if (amount <= 0) return
        money += amount
        events += RunEvent.Gained(amount, why)
    }

    private fun pay(amount: Long, why: String) {
        val a = min(amount, money)
        if (a <= 0) return
        money -= a
        events += RunEvent.Paid(a, why)
    }

    private fun collectIncome(doubles: Boolean) {
        val owned = ownedTiles
        if (owned.isEmpty()) return
        val g = globalMult(doubles)
        val per = ArrayList<Pair<Int, Long>>()
        var raw = 0.0
        for (t in owned) {
            val v = rentOf(t) * t.tenants * tileMult(t, landedOwn)
            if (v > 0) per += t.index to v.roundToLong()
            raw += v
        }
        val total = (raw * g).roundToLong()
        nextIncomeMult = 1.0
        if (total <= 0) return
        money += total
        earned += total
        totalRent += total
        events += RunEvent.Income(total, per, g)
    }

    private fun drawCard() {
        val c = Content.cards.random(rng)
        events += RunEvent.Card(c.title, c.text)
        when (c.id) {
            "inherit" -> gain(40L * season, c.title)
            "fine" -> pay(10L * season, c.title)
            "newcomers" -> ownedTiles.randomOrNull(rng)?.let { addTenants(it, 2) } ?: gain(20, c.title)
            "pipe" -> ownedTiles.filter { it.tenants > 0 }.randomOrNull(rng)?.let { addTenants(it, -it.tenants) }
            "holiday" -> for (o in ownedTiles) addTenants(o, 1)
            "fair" -> nextIncomeMult *= 2
            "taxi" -> { position = 6; events += RunEvent.Jumped(6); marketPending = true }
            "vacation" -> rollsLeft++
            "freefood" -> if (foods.size < Content.FOOD_SLOTS) { foods += "donut"; events += RunEvent.FoodGained("donut") } else gain(20, c.title)
            "renovation" -> ownedTiles.filter { it.level < 3 }.randomOrNull(rng)?.let { it.level++; events += RunEvent.Upgraded(it.index, it.level) }
            "audit" -> pay(money / 10, c.title)
            "jackpot" -> gain(150, c.title)
        }
    }

    // ------------------------------------------------------------ buying, casino, foods

    fun buy() {
        val ph = phase
        check(ph is Phase.Buy)
        val t = tiles[ph.tile]
        val price = priceFor(t)
        check(money >= price)
        money -= price
        discountNextBuy = false
        t.owned = true
        t.boughtSeason = season
        t.tenants = if (has("ads")) capOf(t) else 1
        events += RunEvent.Paid(price, "Покупка")
        events += RunEvent.Bought(t.index)
        say("Куплен «${t.def?.name}» за $price ₽.")
        phase = afterAction()
    }

    fun skipBuy() {
        check(phase is Phase.Buy)
        phase = afterAction()
    }

    /** Bet a quarter or a half of the wallet on a die: 4–6 wins. */
    fun casinoBet(percent: Int) {
        check(phase == Phase.Casino)
        val bet = money * percent.coerceIn(1, 50) / 100
        val die = rng.nextInt(6) + 1
        lastDice = listOf(die)
        events += RunEvent.Rolled(lastDice)
        if (die >= 4) {
            val win = bet * (if (has("lucky")) 2 else 1)
            money += win
            events += RunEvent.CasinoResult(true, win)
            say("Казино: выпало $die, +$win ₽.")
        } else {
            money -= bet
            events += RunEvent.CasinoResult(false, bet)
            say("Казино: выпало $die, −$bet ₽.")
        }
        phase = afterAction()
    }

    fun casinoSkip() {
        check(phase == Phase.Casino)
        phase = afterAction()
    }

    fun useFood(slot: Int) {
        check(phase == Phase.Roll)
        val id = foods.getOrNull(slot) ?: return
        when (id) {
            "donut" -> donutArmed = true
            "coffee" -> rollsLeft++
            "burger" -> { phase = Phase.ChooseTarget("burger", slot); return }
            "beer" -> nextIncomeMult *= 2
            "apple" -> disaster = null
            "croissant" -> gain(40, "Круассан")
            "pizza" -> for (o in ownedTiles) addTenants(o, 1)
            "chocolate" -> discountNextBuy = true
        }
        consumeFood(slot)
    }

    private fun consumeFood(slot: Int) {
        val id = foods[slot]
        events += RunEvent.FoodUsed(id)
        if (has("fridge") && rng.nextBoolean()) say("Холодильник сохранил ${Content.food(id).name.lowercase()}.")
        else foods.removeAt(slot)
    }

    fun chooseTarget(tile: Int) {
        val ph = phase
        check(ph is Phase.ChooseTarget)
        val t = tiles[tile]
        check(t.owned)
        when (ph.what) {
            "burger" -> { addTenants(t, 2); consumeFood(ph.ref); phase = Phase.Roll }
            "blueprint" -> {
                val o = offers[ph.ref]
                val price = blueprintPriceFor(t)
                check(!o.sold && t.level < 3 && money >= price)
                money -= price
                t.level++
                o.sold = true
                events += RunEvent.Paid(price, "Чертёж")
                events += RunEvent.Upgraded(t.index, t.level)
                say("«${t.def?.name}» теперь ${t.level}-го уровня.")
                phase = Phase.Shop(shopMid)
            }
        }
    }

    fun cancelTarget() {
        val ph = phase
        check(ph is Phase.ChooseTarget)
        phase = if (ph.what == "blueprint") Phase.Shop(shopMid) else Phase.Roll
    }

    // ------------------------------------------------------------ shop

    private var shopMid = false

    private fun openShop(mid: Boolean): Phase {
        shopMid = mid
        offers = generateOffers()
        rerollCost = 15
        freeRerollUsed = false
        events += RunEvent.ShopOpened
        return Phase.Shop(mid)
    }

    private fun generateOffers(): List<Offer> {
        val out = ArrayList<Offer>()
        val pool = Content.tools.filter { it.id !in tools }.toMutableList()
        repeat(2) {
            if (pool.isEmpty()) return@repeat
            val totalW = pool.sumOf { it.rarity.weight }
            var r = rng.nextInt(totalW)
            var pick = pool.last()
            for (t in pool) { r -= t.rarity.weight; if (r < 0) { pick = t; break } }
            pool.remove(pick)
            out += Offer(OfferKind.TOOL, pick.id, pick.rarity.price.toLong())
        }
        for (f in Content.foods.shuffled(rng).take(2)) out += Offer(OfferKind.FOOD, f.id, f.price.toLong())
        out += Offer(OfferKind.BLUEPRINT, "blueprint", 0)
        return out
    }

    fun rerollPrice(): Long = if (has("coupon") && !freeRerollUsed) 0 else rerollCost

    fun reroll() {
        check(phase is Phase.Shop)
        val cost = rerollPrice()
        check(money >= cost)
        money -= cost
        if (cost == 0L) freeRerollUsed = true else { events += RunEvent.Paid(cost, "Реролл"); rerollCost += 5 }
        offers = generateOffers()
    }

    fun buyOffer(index: Int) {
        val ph = phase
        check(ph is Phase.Shop)
        val o = offers[index]
        check(!o.sold)
        when (o.kind) {
            OfferKind.TOOL -> {
                check(tools.size < Content.TOOL_SLOTS && money >= o.price)
                money -= o.price
                tools += o.id
                o.sold = true
                events += RunEvent.Paid(o.price, "Покупка")
                events += RunEvent.ToolGained(o.id)
            }
            OfferKind.FOOD -> {
                check(foods.size < Content.FOOD_SLOTS && money >= o.price)
                money -= o.price
                foods += o.id
                o.sold = true
                events += RunEvent.Paid(o.price, "Покупка")
                events += RunEvent.FoodGained(o.id)
            }
            OfferKind.BLUEPRINT -> {
                check(ownedTiles.any { it.level < 3 })
                phase = Phase.ChooseTarget("blueprint", index)
            }
        }
    }

    fun sellTool(index: Int) {
        check(phase is Phase.Shop || phase == Phase.Roll)
        val id = tools.getOrNull(index) ?: return
        val back = Content.tool(id).rarity.price / 2L
        tools.removeAt(index)
        gain(back, "Продажа")
    }

    fun leaveShop() {
        val ph = phase
        check(ph is Phase.Shop)
        phase = if (ph.midSeason) afterAction() else { nextSeason(); Phase.Roll }
    }

    // ------------------------------------------------------------ seasons

    private fun endSeason(): Phase {
        val cleared = earned >= quota
        if (cleared) {
            var bonus = 25L + 15L * season
            if (has("accountant")) bonus += money / 10
            money += bonus
            events += RunEvent.SeasonCleared(season, earned, quota, bonus)
            say("Сезон $season пройден: $earned из $quota ₽. Награда $bonus ₽.")
        } else {
            events += RunEvent.Bankrupt(season, earned, quota)
            say("Сезон $season провален: $earned из $quota ₽.")
        }
        return Phase.SeasonEnd(cleared)
    }

    fun proceed() {
        val ph = phase
        check(ph is Phase.SeasonEnd)
        phase = when {
            !ph.cleared -> Phase.Over(false)
            season >= Content.WIN_SEASON && !endless -> { events += RunEvent.Won(season); Phase.Over(true) }
            else -> openShop(mid = false)
        }
    }

    fun continueEndless() {
        val ph = phase
        check(ph is Phase.Over && ph.won)
        endless = true
        phase = openShop(mid = false)
    }

    private fun nextSeason() {
        season++
        earned = 0
        rollsLeft = Content.ROLLS_PER_SEASON + (if (has("time")) 1 else 0)
        rollsThisSeason = 0
        disaster = if (season >= 3 && rng.nextInt(100) < 70) Content.disasters.random(rng).id else null
        events += RunEvent.SeasonStarted(season, quota, disaster)
        val d = disaster?.let { Content.disaster(it) }
        say("Сезон $season. Цель: $quota ₽." + (if (d != null) " ${d.icon} ${d.name}: ${d.text}." else ""))
    }
}
