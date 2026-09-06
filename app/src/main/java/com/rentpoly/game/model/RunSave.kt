package com.rentpoly.game.model

import org.json.JSONArray
import org.json.JSONObject

/** Whole-run snapshot as JSON. Events are not saved: a restored run starts quiet. */
object RunSave {

    fun toJson(r: Run): String {
        val o = JSONObject()
        o.put("tiles", JSONArray().apply {
            for (t in r.tiles) put(JSONObject().apply {
                put("i", t.index); put("kind", t.kind.name); put("def", t.def?.id ?: JSONObject.NULL)
                put("owned", t.owned); put("tenants", t.tenants); put("level", t.level); put("bought", t.boughtSeason)
            })
        })
        o.put("position", r.position); o.put("money", r.money); o.put("season", r.season); o.put("earned", r.earned)
        o.put("rollsLeft", r.rollsLeft); o.put("rollsThisSeason", r.rollsThisSeason); o.put("totalRent", r.totalRent)
        o.put("tools", JSONArray(r.tools)); o.put("foods", JSONArray(r.foods))
        o.put("disaster", r.disaster ?: JSONObject.NULL); o.put("nextIncomeMult", r.nextIncomeMult)
        o.put("donut", r.donutArmed); o.put("discount", r.discountNextBuy); o.put("rerollCost", r.rerollCost)
        o.put("freeRerollUsed", r.freeRerollUsed); o.put("endless", r.endless)
        o.put("lastDice", JSONArray(r.lastDice)); o.put("landedOwn", r.landedOwn)
        o.put("offers", JSONArray().apply {
            for (f in r.offers) put(JSONObject().apply { put("kind", f.kind.name); put("id", f.id); put("price", f.price); put("sold", f.sold) })
        })
        o.put("phase", phaseJson(r.phase))
        o.put("log", JSONArray(r.log.takeLast(12)))
        return o.toString()
    }

    private fun phaseJson(p: Phase): JSONObject = JSONObject().apply {
        when (p) {
            Phase.Roll -> put("t", "roll")
            is Phase.PickNumber -> { put("t", "pick"); put("max", p.max) }
            is Phase.Buy -> { put("t", "buy"); put("tile", p.tile); put("price", p.price) }
            Phase.Casino -> put("t", "casino")
            is Phase.Shop -> { put("t", "shop"); put("mid", p.midSeason) }
            is Phase.ChooseTarget -> { put("t", "target"); put("what", p.what); put("ref", p.ref) }
            is Phase.SeasonEnd -> { put("t", "season"); put("cleared", p.cleared) }
            is Phase.Over -> { put("t", "over"); put("won", p.won) }
        }
    }

    private fun phaseFrom(o: JSONObject): Phase = when (o.getString("t")) {
        "pick" -> Phase.PickNumber(o.getInt("max"))
        "buy" -> Phase.Buy(o.getInt("tile"), o.getLong("price"))
        "casino" -> Phase.Casino
        "shop" -> Phase.Shop(o.getBoolean("mid"))
        "target" -> Phase.ChooseTarget(o.getString("what"), o.getInt("ref"))
        "season" -> Phase.SeasonEnd(o.getBoolean("cleared"))
        "over" -> Phase.Over(o.getBoolean("won"))
        else -> Phase.Roll
    }

    fun fromJson(json: String): Run? = try {
        val o = JSONObject(json)
        val ta = o.getJSONArray("tiles")
        val tiles = ArrayList<Tile>()
        for (i in 0 until ta.length()) {
            val t = ta.getJSONObject(i)
            val def = if (t.isNull("def")) null else Content.property(t.getString("def"))
            tiles += Tile(t.getInt("i"), TileKind.valueOf(t.getString("kind")), def).apply {
                owned = t.getBoolean("owned"); tenants = t.getInt("tenants"); level = t.getInt("level"); boughtSeason = t.getInt("bought")
            }
        }
        val oa = o.getJSONArray("offers")
        val offers = ArrayList<Offer>()
        for (i in 0 until oa.length()) {
            val f = oa.getJSONObject(i)
            offers += Offer(OfferKind.valueOf(f.getString("kind")), f.getString("id"), f.getLong("price")).apply { sold = f.getBoolean("sold") }
        }
        val phase = phaseFrom(o.getJSONObject("phase"))
        // A run saved mid-shop before restore had no "mid" memory; the phase carries it.
        Run.restore(
            tiles = tiles, position = o.getInt("position"), money = o.getLong("money"), season = o.getInt("season"),
            earned = o.getLong("earned"), rollsLeft = o.getInt("rollsLeft"), rollsThisSeason = o.getInt("rollsThisSeason"),
            totalRent = o.getLong("totalRent"), tools = strings(o.getJSONArray("tools")), foods = strings(o.getJSONArray("foods")),
            disaster = if (o.isNull("disaster")) null else o.getString("disaster"), nextIncomeMult = o.getDouble("nextIncomeMult"),
            donutArmed = o.getBoolean("donut"), discountNextBuy = o.getBoolean("discount"), rerollCost = o.getLong("rerollCost"),
            freeRerollUsed = o.getBoolean("freeRerollUsed"), offers = offers, phase = phase, endless = o.getBoolean("endless"),
            lastDice = ints(o.getJSONArray("lastDice")), landedOwn = o.getInt("landedOwn"), marketPending = false,
            log = strings(o.getJSONArray("log")),
        )
    } catch (e: Exception) {
        null
    }

    private fun strings(a: JSONArray) = List(a.length()) { a.getString(it) }
    private fun ints(a: JSONArray) = List(a.length()) { a.getInt(it) }
}
