package com.rentpoly.game.model

/** The five kinds of property. Tools and perks talk about categories, so owning several of one kind is how synergies start. */
enum class Category(val title: String, val icon: String, val color: Int) {
    HOME("Жильё", "🏠", 0xFF3D7BE6.toInt()),
    FOOD("Еда", "🍔", 0xFFE4572E.toInt()),
    SHOP("Торговля", "🛍️", 0xFFF2A900.toInt()),
    FUN("Развлечения", "🎪", 0xFF8E44AD.toInt()),
    TRANS("Транспорт", "🚌", 0xFF5D6D7E.toInt()),
}

enum class TileKind { START, MARKET, CASINO, TAX, CHANCE, INSPECT, FEST, PROPERTY }

/** Built-in quirks of particular properties. */
enum class Perk(val text: String) {
    NONE(""),
    GROWTH("Каждый ход заезжают 2 жильца"),
    LUXURY("Аренда ×2, но жильцы заезжают через ход"),
    HUB("+1 аренды за каждый другой твой дом этой категории"),
    MAGNET("Попал сюда — +1 жилец во все дома"),
    BOOST("+1 аренды всем домам этой категории"),
}

class PropertyDef(
    val id: String,
    val name: String,
    val cat: Category,
    val price: Int,
    val rent: Int,
    val cap: Int,
    val perk: Perk = Perk.NONE,
)

enum class Rarity(val title: String, val price: Int, val weight: Int) {
    COMMON("обычный", 60, 65), RARE("редкий", 110, 30), LEGENDARY("легендарный", 180, 5)
}

class ToolDef(val id: String, val icon: String, val name: String, val text: String, val rarity: Rarity)

class FoodDef(val id: String, val icon: String, val name: String, val text: String, val price: Int, val needsTarget: Boolean = false)

class DisasterDef(val id: String, val icon: String, val name: String, val text: String)

class CardDef(val id: String, val title: String, val text: String)

object Content {
    const val BOARD_SIZE = 24
    const val TOOL_SLOTS = 5
    const val FOOD_SLOTS = 2
    const val ROLLS_PER_SEASON = 6
    const val WIN_SEASON = 8
    const val START_MONEY = 200L

    /** Fixed layout of non-property squares; everything else is a property slot. */
    val layout: List<TileKind> = List(BOARD_SIZE) { i ->
        when (i) {
            0 -> TileKind.START
            6 -> TileKind.MARKET
            12 -> TileKind.CASINO
            18 -> TileKind.TAX
            3, 15 -> TileKind.CHANCE
            9 -> TileKind.INSPECT
            21 -> TileKind.FEST
            else -> TileKind.PROPERTY
        }
    }

    private fun p(id: String, name: String, cat: Category, price: Int, rent: Int, cap: Int, perk: Perk = Perk.NONE) =
        PropertyDef(id, name, cat, price, rent, cap, perk)

    val properties: List<PropertyDef> = listOf(
        p("khrush", "Хрущёвка", Category.HOME, 60, 4, 4),
        p("dorm", "Общежитие", Category.HOME, 80, 3, 8, Perk.GROWTH),
        p("hostel", "Хостел", Category.HOME, 70, 5, 4, Perk.MAGNET),
        p("newbuild", "Новостройка", Category.HOME, 110, 7, 5),
        p("stalinka", "Сталинка", Category.HOME, 130, 9, 4),
        p("loft", "Лофт", Category.HOME, 140, 11, 3),
        p("townhouse", "Таунхаус", Category.HOME, 170, 12, 4, Perk.BOOST),
        p("penthouse", "Пентхаус", Category.HOME, 220, 18, 2, Perk.LUXURY),

        p("shawarma", "Шаурма у метро", Category.FOOD, 70, 6, 3),
        p("canteen", "Столовая", Category.FOOD, 80, 4, 6),
        p("bakery", "Пекарня", Category.FOOD, 90, 7, 3, Perk.BOOST),
        p("coffee", "Кофейня", Category.FOOD, 100, 8, 3),
        p("pizza", "Пиццерия", Category.FOOD, 120, 9, 4),
        p("sushi", "Суши-бар", Category.FOOD, 130, 10, 3),
        p("restaurant", "Ресторан", Category.FOOD, 180, 14, 3, Perk.LUXURY),
        p("foodcourt", "Фудкорт", Category.FOOD, 200, 8, 8, Perk.HUB),

        p("kiosk", "Ларёк", Category.SHOP, 50, 3, 5),
        p("flowers", "Цветы", Category.SHOP, 70, 5, 4),
        p("barber", "Барбершоп", Category.SHOP, 100, 8, 3),
        p("pharmacy", "Аптека", Category.SHOP, 110, 7, 5),
        p("boutique", "Бутик", Category.SHOP, 150, 13, 2, Perk.LUXURY),
        p("bazaar", "Рынок «Садовод»", Category.SHOP, 160, 6, 9, Perk.GROWTH),
        p("cars", "Автосалон", Category.SHOP, 190, 16, 3),
        p("mall", "ТЦ «Мега»", Category.SHOP, 200, 15, 6, Perk.HUB),

        p("rink", "Каток", Category.FUN, 80, 6, 4),
        p("karaoke", "Караоке", Category.FUN, 110, 8, 4, Perk.BOOST),
        p("cinema", "Кинотеатр", Category.FUN, 120, 9, 4),
        p("bowling", "Боулинг", Category.FUN, 130, 10, 4),
        p("aquapark", "Аквапарк", Category.FUN, 160, 12, 5),
        p("club", "Ночной клуб", Category.FUN, 180, 14, 4, Perk.LUXURY),
        p("lunapark", "Парк аттракционов", Category.FUN, 210, 15, 5, Perk.MAGNET),
        p("stadium", "Стадион", Category.FUN, 240, 12, 10, Perk.HUB),

        p("bus", "Автобус", Category.TRANS, 60, 4, 4),
        p("parking", "Парковка", Category.TRANS, 70, 3, 7),
        p("taxi", "Таксопарк", Category.TRANS, 90, 7, 3),
        p("carshare", "Каршеринг", Category.TRANS, 110, 8, 4),
        p("metro", "Метро", Category.TRANS, 140, 9, 6, Perk.MAGNET),
        p("station", "Вокзал", Category.TRANS, 150, 10, 5, Perk.HUB),
        p("port", "Порт", Category.TRANS, 200, 13, 6, Perk.BOOST),
        p("airport", "Аэропорт", Category.TRANS, 260, 20, 4, Perk.LUXURY),
    )

    fun property(id: String): PropertyDef = properties.first { it.id == id }

    private fun t(id: String, icon: String, name: String, text: String, r: Rarity) = ToolDef(id, icon, name, text, r)

    val tools: List<ToolDef> = listOf(
        t("dice2", "🎲", "Второй кубик", "Бросаешь два кубика. Дубль — доход ×2 в этот ход", Rarity.RARE),
        t("magnet", "🧲", "Магнит", "Каждый ход +1 жилец в случайный твой дом", Rarity.COMMON),
        t("lift", "🛗", "Лифт", "Вместимость всех домов +1", Rarity.COMMON),
        t("cat", "🐈", "Кот", "Жильё: аренда +3", Rarity.COMMON),
        t("delivery", "🛵", "Доставка", "Еда: аренда +3", Rarity.COMMON),
        t("showcase", "🪟", "Витрина", "Торговля: аренда +3", Rarity.COMMON),
        t("poster", "🎟️", "Афиша", "Развлечения: аренда +3", Rarity.COMMON),
        t("subway", "🚇", "Проездной", "Транспорт: аренда +3", Rarity.COMMON),
        t("fullhouse", "💎", "Аншлаг", "Дом с полными жильцами платит ×1.5", Rarity.RARE),
        t("district", "🏘️", "Квартал", "За каждые 3 дома одной категории весь доход ×1.3", Rarity.RARE),
        t("monopoly", "👑", "Монополист", "Владеешь всей стороной доски — её дома платят ×2", Rarity.RARE),
        t("urbanist", "🌆", "Урбанист", "Каждый твой дом даёт +1 аренды соседним твоим домам", Rarity.COMMON),
        t("usurer", "💸", "Ростовщик", "Доход ×1.5, но каждый ход −5 % денег", Rarity.RARE),
        t("ads", "📣", "Реклама", "Купленный дом сразу заселён полностью", Rarity.COMMON),
        t("accountant", "🧾", "Бухгалтер", "В конце сезона +10 % денег", Rarity.COMMON),
        t("mortgage", "🏦", "Ипотека", "Дома дешевле на 30 %", Rarity.COMMON),
        t("coupon", "🔁", "Купон", "Первый реролл в магазине бесплатный", Rarity.COMMON),
        t("fridge", "🧊", "Холодильник", "Еда с шансом 50 % не расходуется", Rarity.RARE),
        t("inflation", "📈", "Инфляция", "Аренда всех домов +1 за каждый пройденный сезон", Rarity.RARE),
        t("lucky", "🍀", "Везунчик", "В казино выигрыш ×3 вместо ×2", Rarity.COMMON),
        t("insurance", "🛡️", "Страховка", "Налог и проверка тебя не касаются", Rarity.COMMON),
        t("rocket", "🚀", "Ракета", "Прошёл Старт — +1 жилец во все дома", Rarity.RARE),
        t("time", "⏳", "Песочные часы", "+1 ход в каждом сезоне", Rarity.RARE),
        t("miser", "🧮", "Скряга", "Доход +10 % за каждые 100 ₽ в кошельке (до +100 %)", Rarity.RARE),
        t("hype", "🔥", "Хайп", "Дом, купленный в этом сезоне, платит ×3", Rarity.COMMON),
        t("crane", "🏗️", "Кран", "Чертежи на 50 % дешевле", Rarity.COMMON),
        t("sniper", "🎯", "Снайпер", "Попал на свой дом: +2 жильца и ×3 вместо ×2", Rarity.COMMON),
        t("rainbow", "🌈", "Радуга", "Владеешь всеми 5 категориями — доход ×2", Rarity.LEGENDARY),
        t("skyline", "🏙️", "Небоскрёбы", "Дома 3-го уровня платят ещё ×2", Rarity.LEGENDARY),
    )

    fun tool(id: String): ToolDef = tools.first { it.id == id }

    private fun f(id: String, icon: String, name: String, text: String, price: Int, target: Boolean = false) =
        FoodDef(id, icon, name, text, price, target)

    val foods: List<FoodDef> = listOf(
        f("donut", "🍩", "Пончик", "Следующий бросок — выбираешь число сам", 30),
        f("coffee", "☕", "Кофе", "+1 ход в этом сезоне", 35),
        f("burger", "🍔", "Бургер", "+2 жильца в выбранный дом", 20, target = true),
        f("beer", "🍺", "Пиво", "Следующий доход ×2", 40),
        f("apple", "🍎", "Яблоко", "Отменяет катастрофу этого сезона", 25),
        f("croissant", "🥐", "Круассан", "+40 ₽ сразу", 20),
        f("pizza", "🍕", "Пицца", "+1 жилец во все твои дома", 35),
        f("chocolate", "🍫", "Шоколад", "Следующий дом −50 % к цене", 30),
    )

    fun food(id: String): FoodDef = foods.first { it.id == id }

    val disasters: List<DisasterDef> = listOf(
        DisasterDef("blizzard", "❄️", "Метель", "Жильцы заезжают только через ход"),
        DisasterDef("aliens", "👽", "Пришельцы", "Каждый ход случайный дом теряет 2 жильцов"),
        DisasterDef("rights", "📜", "Права жильцов", "Вся аренда −25 %"),
        DisasterDef("storm", "🌪️", "Буря", "Кубик показывает только 1–3"),
        DisasterDef("roadworks", "🚧", "Ремонт дорог", "Старт не платит"),
        DisasterDef("blackout", "💡", "Отключение", "Развлечения и Торговля платят вдвое меньше"),
    )

    fun disaster(id: String): DisasterDef = disasters.first { it.id == id }

    val cards: List<CardDef> = listOf(
        CardDef("inherit", "Наследство", "Дальняя тётя оставила тебе денег."),
        CardDef("fine", "Штраф", "Припарковался на газоне."),
        CardDef("newcomers", "Новосёлы", "В один из домов заехала большая семья: +2 жильца."),
        CardDef("pipe", "Прорыв трубы", "Один дом опустел: жильцы съехали."),
        CardDef("holiday", "Праздник", "Город гуляет: +1 жилец во все дома."),
        CardDef("fair", "Ярмарка", "Следующий доход ×2."),
        CardDef("taxi", "Такси", "Тебя подбросили прямо на Рынок."),
        CardDef("vacation", "Отгул", "+1 ход в этом сезоне."),
        CardDef("freefood", "Угощение", "Бесплатный пончик. Если места нет — +20 ₽."),
        CardDef("renovation", "Реновация", "Город отремонтировал один твой дом: +1 уровень."),
        CardDef("audit", "Аудит", "Налоговая нашла ошибку: −10 % денег."),
        CardDef("jackpot", "Джекпот", "Нашёл выигрышный билет."),
    )

    /** Rent target per season. Beyond the list it keeps multiplying. */
    fun quota(season: Int): Long {
        val base = longArrayOf(70, 400, 1_200, 3_000, 6_000, 12_000, 22_000, 40_000)
        if (season <= base.size) return base[season - 1]
        var q = base.last()
        repeat(season - base.size) { q = (q * 2.2).toLong() }
        return q
    }

    fun blueprintPrice(level: Int): Int = when (level) { 0 -> 40; 1 -> 80; else -> 160 }
}
