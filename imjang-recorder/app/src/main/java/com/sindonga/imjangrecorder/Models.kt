package com.sindonga.imjangrecorder

import org.json.JSONArray
import org.json.JSONObject

data class Card(
    val id: String,
    val time: String,
    val apt: String,
    val dong: String,
    val deal: String,
    val price: String,
    val memo: String
)

data class Tour(
    val id: String,
    val title: String,
    val date: String,
    val time: String,
    val meet: String,
    val cards: List<Card>
)

data class ImjangData(
    val activeId: String,
    val tours: List<Tour>
)

fun parseImjang(json: JSONObject): ImjangData {
    val tours = ArrayList<Tour>()
    val arr = json.optJSONArray("tours") ?: JSONArray()
    for (i in 0 until arr.length()) {
        val t = arr.optJSONObject(i) ?: continue
        val cards = ArrayList<Card>()
        val carr = t.optJSONArray("cards") ?: JSONArray()
        for (j in 0 until carr.length()) {
            val c = carr.optJSONObject(j) ?: continue
            cards.add(
                Card(
                    id = c.optString("id"),
                    time = c.optString("time"),
                    apt = c.optString("apt"),
                    dong = c.optString("dong"),
                    deal = c.optString("deal"),
                    price = c.optString("price"),
                    memo = c.optString("memo")
                )
            )
        }
        tours.add(
            Tour(
                id = t.optString("id"),
                title = t.optString("title"),
                date = t.optString("date"),
                time = t.optString("time"),
                meet = t.optString("meet"),
                cards = cards
            )
        )
    }
    return ImjangData(json.optString("activeId"), tours)
}
