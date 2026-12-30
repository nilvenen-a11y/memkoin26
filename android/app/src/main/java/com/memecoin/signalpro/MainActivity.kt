package com.memecoin.signalpro

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalTime
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

private val Bg = Color(0xFF0B1220)
private val Panel = Color(0xFF151F30)
private val Muted = Color(0xFF91A0B7)
private val Green = Color(0xFF16C784)
private val Red = Color(0xFFEA3943)

// Curated meme-token candidates. Each is still checked against Bybit's live
// instrument list; no CoinGecko ticker is blindly treated as a tradable symbol.
private val MEME_BASES = listOf(
    "DOGE", "SHIB", "PEPE", "BONK", "WIF", "FLOKI", "MEME", "BOME", "TURBO", "MEW",
    "POPCAT", "BRETT", "NEIRO", "MOG", "PONKE", "GOAT", "ACT", "PNUT", "WHY", "1000SATS",
    "1000CAT", "1000CHEEMS", "1000RATS", "1000TURBO", "LADYS", "BABYDOGE", "DOGS", "BAN",
    "MOODENG", "CHILLGUY", "HIPPO", "GIGA", "SPX", "TRUMP", "MELANIA", "KOMA", "ARC",
    "AVA", "FWOG", "MYRO", "SLERF", "JUP", "PENGU", "NEIROCTO", "CAT", "TOSHI"
)

data class Signal(
    val symbol: String, val side: String, val score: Int, val createdAt: String,
    val entry: Double, val stop: Double, val tp1: Double, val tp2: Double,
    val rr: Double, val explanation: String, val price: Double, val turnover: Double
)

data class Candle(val time: Long, val open: Double, val high: Double, val low: Double, val close: Double, val volume: Double)
data class Ticker(val symbol: String, val last: Double, val turnover: Double, val bid: Double, val ask: Double, val funding: Double)

class BybitPublicApi {
    private val http = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()
    private val root = "https://api.bybit.com"

    private suspend fun get(path: String): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(root + path).get().build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("Bybit HTTP ${r.code}")
            JSONObject(r.body?.string() ?: error("Empty Bybit response")).also {
                if (it.optInt("retCode", -1) != 0) error("Bybit: ${it.optString("retMsg")}")
            }
        }
    }

    suspend fun tickers(): Map<String, Ticker> {
        val instruments = get("/v5/market/instruments-info?category=linear&limit=1000")
            .getJSONObject("result").getJSONArray("list")
        val active = mutableSetOf<String>()
        for (i in 0 until instruments.length()) {
            val o = instruments.getJSONObject(i)
            if (o.optString("status") == "Trading" && o.optString("quoteCoin") == "USDT") active += o.optString("symbol")
        }
        val list = get("/v5/market/tickers?category=linear").getJSONObject("result").getJSONArray("list")
        val out = mutableMapOf<String, Ticker>()
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i); val symbol = o.optString("symbol")
            if (symbol !in active) continue
            val last = o.optString("lastPrice").toDoubleOrNull() ?: continue
            out[symbol] = Ticker(symbol, last, o.optString("turnover24h").toDoubleOrNull() ?: 0.0,
                o.optString("bid1Price").toDoubleOrNull() ?: 0.0,
                o.optString("ask1Price").toDoubleOrNull() ?: 0.0,
                o.optString("fundingRate").toDoubleOrNull() ?: 0.0)
        }
        return out
    }

    suspend fun candles(symbol: String, interval: String, limit: Int = 150): List<Candle> {
        val o = get("/v5/market/kline?category=linear&symbol=$symbol&interval=$interval&limit=$limit")
        val a = o.getJSONObject("result").getJSONArray("list")
        val rows = mutableListOf<Candle>()
        for (i in 0 until a.length()) {
            val x = a.getJSONArray(i)
            rows += Candle(x.getString(0).toLong(), x.getString(1).toDouble(), x.getString(2).toDouble(),
                x.getString(3).toDouble(), x.getString(4).toDouble(), x.getString(5).toDouble())
        }
        // Bybit includes the currently-forming candle at index zero; discard it.
        return rows.sortedBy { it.time }.dropLast(1)
    }
}

private fun ema(values: List<Double>, period: Int): Double {
    val k = 2.0 / (period + 1.0); var v = values.first()
    for (x in values.drop(1)) v = x * k + v * (1 - k)
    return v
}
private fun rsi(values: List<Double>, period: Int = 14): Double {
    val changes = values.zipWithNext { a, b -> b - a }.takeLast(period)
    val gain = changes.filter { it > 0 }.sum() / period
    val loss = -changes.filter { it < 0 }.sum() / period
    return if (loss == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + gain / loss)
}
private fun atr(c: List<Candle>, period: Int = 14): Double {
    val tr = c.zipWithNext().map { (p, x) -> max(x.high - x.low, max(abs(x.high - p.close), abs(x.low - p.close))) }
    return tr.takeLast(period).average()
}

class SignalVm : ViewModel() {
    var signals by mutableStateOf<List<Signal>>(emptyList())
    var history by mutableStateOf<List<Signal>>(emptyList())
    var status by mutableStateOf("Ready · waiting for scan")
    var loading by mutableStateOf(false)
    var error by mutableStateOf("")
    var threshold by mutableIntStateOf(85)
    var refreshSeconds by mutableIntStateOf(60)
    var scanned by mutableIntStateOf(0)
    private val api = BybitPublicApi()
    private var pollStarted = false

    fun scan() {
        if (loading) return
        viewModelScope.launch {
            loading = true; error = ""
            try {
                val tickerMap = api.tickers()
                val symbols = MEME_BASES.map { it + "USDT" }.filter { tickerMap.containsKey(it) }
                scanned = symbols.size
                val gate = Semaphore(4)
                val found = symbols.map { symbol -> async(Dispatchers.IO) {
                    gate.withPermit { try { evaluate(symbol, tickerMap.getValue(symbol)) } catch (_: Exception) { null } }
                } }.awaitAll().filterNotNull().sortedByDescending { it.score }
                signals = found.filter { it.score >= threshold }
                val now = System.currentTimeMillis()
                history = (found.filter { it.score >= threshold } + history).distinctBy { it.symbol + it.side + (it.createdAt.take(16)) }.take(250)
                status = "Bybit live · $scanned meme pairs · updated ${LocalTime.now().withNano(0)}"
            } catch (e: Exception) {
                error = e.message ?: "Network error"; status = "Scan failed · check internet connection"
            } finally { loading = false }
        }
    }

    private suspend fun evaluate(symbol: String, t: Ticker): Signal? {
        if (t.turnover < 1_000_000 || t.bid <= 0 || t.ask <= 0) return null
        val spread = (t.ask - t.bid) / ((t.ask + t.bid) / 2.0) * 100.0
        if (spread > 0.35 || abs(t.funding) > 0.003) return null
        val (m5, m15, h1) = coroutineScope {
            listOf(
                async { api.candles(symbol, "5") }, async { api.candles(symbol, "15") }, async { api.candles(symbol, "60") }
            ).awaitAll()
        }
        if (m5.size < 60 || m15.size < 60 || h1.size < 60) return null
        val close5 = m5.map { it.close }; val close15 = m15.map { it.close }; val close1 = h1.map { it.close }
        val last = m5.last(); val a = atr(m5)
        val atrPct = a / last.close * 100.0
        if (atrPct !in 0.15..8.0) return null
        val volAvg = m5.takeLast(21).dropLast(1).map { it.volume }.average()
        val volRatio = if (volAvg > 0) last.volume / volAvg else 0.0
        val typicalVol = m5.takeLast(20).map { ((it.high + it.low + it.close) / 3.0) * it.volume }
        val vwap = typicalVol.sum() / m5.takeLast(20).sumOf { it.volume }.coerceAtLeast(1e-12)
        val r = rsi(close5)
        val checksLong = listOf(
            last.close > ema(close15, 50), ema(close5, 9) > ema(close5, 21),
            ema(close15, 9) > ema(close15, 21), close1.last() > ema(close1, 50),
            r in 52.0..72.0, volRatio >= 1.5, last.close > vwap
        )
        val checksShort = listOf(
            last.close < ema(close15, 50), ema(close5, 9) < ema(close5, 21),
            ema(close15, 9) < ema(close15, 21), close1.last() < ema(close1, 50),
            r in 28.0..48.0, volRatio >= 1.5, last.close < vwap
        )
        val longScore = checksLong.count { it }; val shortScore = checksShort.count { it }
        val side = if (longScore > shortScore) "LONG" else "SHORT"
        val passed = max(longScore, shortScore); val score = (passed * 100.0 / 7.0).toInt()
        if (score < threshold || passed < 6) return null
        val dist = max(a * 1.5, last.close * 0.003)
        val entry = t.last
        val stop = if (side == "LONG") entry - dist else entry + dist
        val tp1 = if (side == "LONG") entry + dist * 2 else entry - dist * 2
        val tp2 = if (side == "LONG") entry + dist * 3 else entry - dist * 3
        return Signal(symbol, side, score, Instant.now().toString(), entry, stop, tp1, tp2, 2.0,
            "$passed/7 checks · 5m trigger, 15m confirmation, 1h trend · RSI ${"%.1f".format(r)} · volume ${"%.1f".format(volRatio)}x",
            t.last, t.turnover)
    }

    fun startPolling() {
        if (pollStarted) return
        pollStarted = true
        viewModelScope.launch { while (true) { scan(); delay(refreshSeconds * 1000L) } }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { SignalApp() } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SignalApp(vm: SignalVm = viewModel()) {
    var showSettings by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.startPolling() }
    MaterialTheme(colorScheme = darkColorScheme(primary = Green, background = Bg, surface = Panel, onBackground = Color.White)) {
        Scaffold(containerColor = Bg, topBar = {
            TopAppBar(title = { Column {
                Text("MEMECOIN AI", fontWeight = FontWeight.Bold, color = Color.White)
                Text("SIGNAL PRO · BYBIT · ON-DEVICE", style = MaterialTheme.typography.labelSmall, color = Muted)
            } }, actions = {
                IconButton(onClick = { vm.scan() }) { Icon(Icons.Default.Refresh, "Scan", tint = Color.White) }
                IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Settings", tint = Color.White) }
            }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Bg))
        }) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricCard("SIGNALS", vm.signals.size.toString(), Modifier.weight(1f))
                    MetricCard("LONG", vm.signals.count { it.side == "LONG" }.toString(), Modifier.weight(1f), Green)
                    MetricCard("SHORT", vm.signals.count { it.side == "SHORT" }.toString(), Modifier.weight(1f), Red)
                }
                Text(vm.status, color = Muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                Text("SCANNER · ${vm.scanned} pairs checked · threshold ${vm.threshold}%", color = Muted,
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp))
                if (vm.error.isNotBlank()) Text(vm.error, color = Red, modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp))
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Qualified signals", color = Color.White, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { showHistory = !showHistory }) { Text(if (showHistory) "LIVE" else "HISTORY") }
                    if (vm.loading) CircularProgressIndicator(Modifier.size(18.dp), color = Green, strokeWidth = 2.dp)
                }
                val shown = if (showHistory) vm.history else vm.signals
                if (shown.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (vm.loading) "Scanning Bybit markets…" else "No qualifying signals", color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text("The scanner runs locally on this phone.", color = Muted)
                        if (!vm.loading) TextButton(onClick = { vm.scan() }) { Text("SCAN NOW") }
                    }
                } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(shown) { SignalCard(it) }
                }
                Text("PUBLIC DATA ONLY · SIGNALS ONLY · NO ORDER EXECUTION", color = Muted,
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.fillMaxWidth().padding(12.dp), textAlign = TextAlign.Center)
            }
        }
        if (showSettings) AlertDialog(onDismissRequest = { showSettings = false }, title = { Text("Scanner settings") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Minimum signal score: ${vm.threshold}%", color = Color.White)
                Slider(value = vm.threshold.toFloat(), onValueChange = { vm.threshold = it.toInt() }, valueRange = 70f..100f, steps = 5)
                Text("Refresh interval", color = Color.White)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(30, 60, 120, 300).forEach { sec -> FilterChip(selected = vm.refreshSeconds == sec,
                        onClick = { vm.refreshSeconds = sec }, label = { Text("${sec}s") }) }
                }
                Text("No API key or server required. The app uses public Bybit market data. Scanning pauses when Android suspends the app.", color = Muted,
                    style = MaterialTheme.typography.bodySmall)
            } }, confirmButton = { TextButton(onClick = { showSettings = false; vm.scan() }) { Text("Save & scan") } })
    }
}

@Composable
fun MetricCard(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = Color.White) {
    Column(modifier.background(Panel, RoundedCornerShape(14.dp)).padding(12.dp)) {
        Text(label, color = Muted, style = MaterialTheme.typography.labelSmall)
        Text(value, color = valueColor, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
fun SignalCard(s: Signal) {
    var expanded by remember { mutableStateOf(false) }; val sideColor = if (s.side == "LONG") Green else Red
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(16.dp)).clickable { expanded = !expanded }.padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(s.symbol, color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                Text(s.createdAt.take(19).replace("T", " "), color = Muted, style = MaterialTheme.typography.labelSmall)
            }
            Surface(color = sideColor.copy(alpha = .15f), shape = RoundedCornerShape(8.dp)) {
                Text(s.side, color = sideColor, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            }
            Spacer(Modifier.width(10.dp)); Text("${s.score}/100", color = Green, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Level("ENTRY", s.entry); Level("STOP", s.stop, Red); Level("TP1", s.tp1, Green)
        }
        if (expanded) {
            HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Muted.copy(alpha = .25f))
            Text("TP2: ${"%.8g".format(s.tp2)}", color = Green)
            Text("Risk / Reward: %.2f : 1".format(s.rr), color = Color.White)
            Text("24h turnover: $${"%.0f".format(s.turnover)}", color = Muted)
            Text(s.explanation, color = Muted, style = MaterialTheme.typography.bodySmall)
        } else Text("Tap for details", color = Muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
fun Level(label: String, value: Double, color: Color = Color.White) {
    Column { Text(label, color = Muted, style = MaterialTheme.typography.labelSmall)
        Text(if (value == 0.0) "—" else "%.8g".format(value), color = color, fontWeight = FontWeight.SemiBold) }
}
