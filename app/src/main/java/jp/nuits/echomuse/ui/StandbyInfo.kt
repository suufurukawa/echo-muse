package jp.nuits.echomuse.ui

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

// Build #14: standby info fetched directly by the device (zero Muse tokens).
// Weather: Open-Meteo (CC BY 4.0, credit shown on screen).
// News: Yahoo! News topics RSS (personal use on this home device only).
// Market: Yahoo Finance chart endpoint (unofficial; if it stops, the
// display simply shows the last value with its time, then "--").

data class StandbyInfo(
    val weatherLine: String = "",
    val weatherSubLine: String = "",
    val newsLines: List<String> = emptyList(),
    val marketLine: String = "",
    val marketSubLine: String = "",
)

object StandbyInfoFetcher {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    private val JST: ZoneId = ZoneId.of("Asia/Tokyo")
    private val HM: DateTimeFormatter = DateTimeFormatter.ofPattern("H:mm")

    private fun get(url: String): String? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("User-Agent", UA)
        if (conn.responseCode != 200) {
            conn.disconnect()
            null
        } else {
            val text = BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { it.readText() }
            conn.disconnect()
            text
        }
    } catch (e: Exception) {
        null
    }

    private fun weatherName(code: Int): String = when (code) {
        0 -> "快晴"
        1 -> "おおむね晴れ"
        2 -> "晴れ時々曇り"
        3 -> "曇り"
        45, 48 -> "霧"
        51, 53, 55 -> "霧雨"
        56, 57 -> "着氷性霧雨"
        61 -> "弱い雨"
        63 -> "雨"
        65 -> "強い雨"
        66, 67 -> "着氷性の雨"
        71 -> "弱い雪"
        73 -> "雪"
        75 -> "大雪"
        77 -> "雪粒"
        80, 81, 82 -> "にわか雨"
        85, 86 -> "にわか雪"
        95 -> "雷雨"
        96, 99 -> "ひょうを伴う雷雨"
        else -> "天気不明"
    }

    // Returns (line, subLine) or null on failure.
    fun fetchWeather(): Pair<String, String>? {
        // Hachioji Minamino, fixed location (build #14 confirmation).
        val url = "https://api.open-meteo.com/v1/forecast?latitude=35.635&longitude=139.365" +
            "&current=temperature_2m,weather_code" +
            "&daily=temperature_2m_max,temperature_2m_min" +
            "&minutely_15=temperature_2m,weather_code" +
            "&forecast_days=1&forecast_minutely_15=12&timezone=Asia%2FTokyo"
        val body = get(url) ?: return null
        return try {
            val root = JSONObject(body)
            val current = root.getJSONObject("current")
            val temp = current.getDouble("temperature_2m")
            val code = current.getInt("weather_code")
            val daily = root.getJSONObject("daily")
            val max = daily.getJSONArray("temperature_2m_max").getDouble(0)
            val min = daily.getJSONArray("temperature_2m_min").getDouble(0)
            val line = "みなみ野 ${weatherName(code)} ${temp.roundToInt()}℃" +
                " 最高${max.roundToInt()}/最低${min.roundToInt()}℃"
            // Next 2 hours, every 30 minutes (indices 2,4,6,8 of 15-min data).
            val m15 = root.getJSONObject("minutely_15")
            val times = m15.getJSONArray("time")
            val temps = m15.getJSONArray("temperature_2m")
            val codes = m15.getJSONArray("weather_code")
            val parts = mutableListOf<String>()
            for (i in listOf(4, 8)) {
                if (i < times.length()) {
                    val t = LocalDateTime.parse(times.getString(i))
                    parts.add("${HM.format(t)} ${weatherName(codes.getInt(i))} ${temps.getDouble(i).roundToInt()}℃")
                }
            }
            val sub = if (parts.isEmpty()) "" else "この先 " + parts.joinToString("　") + "（Open-Meteo）"
            line to sub
        } catch (e: Exception) {
            null
        }
    }

    // Returns up to 3 headlines, or null on failure.
    fun fetchNews(): List<String>? {
        val body = get("https://news.yahoo.co.jp/rss/topics/top-picks.xml") ?: return null
        val titles = mutableListOf<String>()
        val itemRegex = Regex("<item>.*?</item>", RegexOption.DOT_MATCHES_ALL)
        val titleRegex = Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>", RegexOption.DOT_MATCHES_ALL)
        for (item in itemRegex.findAll(body)) {
            val m = titleRegex.find(item.value) ?: continue
            val title = m.groupValues[1]
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'")
                .trim()
            if (title.isNotEmpty()) titles.add("・" + if (title.length > 23) title.take(23) + "…" else title)
            if (titles.size >= 3) break
        }
        return titles.ifEmpty { null }
    }

    private data class Quote(val price: Double, val change: Double, val timeSec: Long)

    private fun fetchQuote(symbolEncoded: String): Quote? {
        val body = get("https://query1.finance.yahoo.com/v8/finance/chart/$symbolEncoded?interval=5m&range=1d")
            ?: return null
        return try {
            val meta = JSONObject(body).getJSONObject("chart").getJSONArray("result")
                .getJSONObject(0).getJSONObject("meta")
            val price = meta.getDouble("regularMarketPrice")
            val change = if (meta.has("fulldayChange")) meta.getDouble("fulldayChange")
            else price - meta.optDouble("previousClose", price)
            Quote(price, change, meta.optLong("regularMarketTime", 0L))
        } catch (e: Exception) {
            null
        }
    }

    private fun fmtChange(change: Double, digits: Int): String {
        val sign = if (change >= 0) "+" else ""
        return sign + "%,.${digits}f".format(change)
    }

    // Returns (line, subLine) or null when both quotes fail.
    fun fetchMarket(): Pair<String, String>? {
        val nkd = fetchQuote("NKD%3DF") // CME Nikkei 225 futures (USD), ~10 min delay
        val usdjpy = fetchQuote("JPY%3DX")
        if (nkd == null && usdjpy == null) return null
        val parts = mutableListOf<String>()
        if (nkd != null) {
            parts.add("CME日経 %,.0f(%s)".format(nkd.price, fmtChange(nkd.change, 0)))
        } else {
            parts.add("CME日経 --")
        }
        if (usdjpy != null) {
            parts.add("ドル円 %,.2f(%s)".format(usdjpy.price, fmtChange(usdjpy.change, 2)))
        } else {
            parts.add("ドル円 --")
        }
        val timeSec = maxOf(nkd?.timeSec ?: 0L, usdjpy?.timeSec ?: 0L)
        val timeText = if (timeSec > 0) {
            HM.format(LocalDateTime.ofInstant(Instant.ofEpochSecond(timeSec), JST))
        } else {
            "--"
        }
        return parts.joinToString("　") to "価格時刻 $timeText（先物約10分遅延）"
    }
}
