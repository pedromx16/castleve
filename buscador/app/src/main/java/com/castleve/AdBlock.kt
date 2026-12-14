package com.castleve

import java.net.URL

/**
 * Bloqueio de anúncios leve, só por nome de site (sem baixar listas, sem gastar memória).
 * Três regras: trecho no nome (lista antiga), domínio exato ou subdomínio de uma rede de anúncios,
 * e nomes do tipo "ads.exemplo.com".
 */
object AdBlock {
    /** Se o nome do site tiver um destes trechos, é anúncio. */
    private val keywords = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "adservice.google", "imasdk.googleapis.com",
        "adsystem.com", "adnxs.com", "taboola.com", "outbrain.com", "popads", "popcash", "propellerads",
        "exoclick", "juicyads", "trafficjunky", "adsterra", "onclickads", "clickadu", "pubmatic.com",
        "rubiconproject.com",
    )

    /** Redes de anúncio: vale o domínio e qualquer subdomínio dele. */
    private val domains = hashSetOf(
        "googletagservices.com", "2mdn.net", "moatads.com", "adsrvr.org", "adform.net", "advertising.com",
        "criteo.com", "criteo.net", "casalemedia.com", "indexww.com", "openx.net", "smartadserver.com",
        "sharethrough.com", "spotxchange.com", "springserve.com", "teads.tv", "tremorhub.com", "yieldmo.com",
        "33across.com", "bidswitch.net", "contextweb.com", "lijit.com", "mgid.com", "revcontent.com",
        "zemanta.com", "adskeeper.com", "adcash.com", "a-ads.com", "admaven.com", "bidvertiser.com",
        "monetag.com", "hilltopads.net", "hilltopads.com", "exosrv.com", "exdynsrv.com", "realsrv.com",
        "magsrv.com", "highperformanceformat.com", "profitablegatecpm.com", "effectivegatecpm.com",
        "ero-advertising.com", "trafficfactory.biz", "adsafeprotected.com", "doubleverify.com",
        "serving-sys.com", "adroll.com", "quantserve.com", "scorecardresearch.com",
        // redirecionadores de anúncio/afiliado vistos em páginas de filmes
        "inkvm.com", "1wpyak.life", "r1waeli.com",
    )

    /** Endereços de anúncio pelo formato (ex.: "afu.php?zoneid=123"), mesmo em sites que não estão na lista. */
    private val adUrl = Regex("""[?&]zoneid=\d+|/afu\.php|popunder|/adserve""", RegexOption.IGNORE_CASE)

    /** "ads.exemplo.com", "adserver.exemplo.com.br"... (precisa de pelo menos 3 partes no nome). */
    private val labels = setOf("ads", "ad", "adserver", "adservice", "adserving", "banners", "popunder")

    fun isAdHost(host: String): Boolean {
        val h = host.lowercase()
        if (h.isEmpty()) return false
        if (keywords.any { h.contains(it) }) return true
        if (h.count { it == '.' } >= 2 && h.substringBefore('.') in labels) return true
        var d = h
        while (true) {
            if (d in domains) return true
            val i = d.indexOf('.')
            if (i < 0) return false
            d = d.substring(i + 1)
        }
    }

    fun isAd(url: String): Boolean {
        val h = try { URL(url).host } catch (e: Exception) { return false }
        return (h != null && isAdHost(h)) || adUrl.containsMatchIn(url)
    }

    /** Esconde os quadros de anúncio que sobraram na página (o bloqueio de rede já tira a maioria). */
    const val HIDE_JS = """(function(){try{var id='__cl_ads';if(document.getElementById(id))return;
var s=document.createElement('style');s.id=id;
s.textContent='ins.adsbygoogle,.adsbygoogle,[id^="google_ads_"],[id^="div-gpt-ad"],[id^="aswift_"],iframe[src*="doubleclick.net"],iframe[src*="googlesyndication.com"],iframe[src*="exoclick"],iframe[src*="adsterra"],iframe[src*="popads"]{display:none!important}';
(document.head||document.documentElement).appendChild(s)}catch(e){}})()"""
}
