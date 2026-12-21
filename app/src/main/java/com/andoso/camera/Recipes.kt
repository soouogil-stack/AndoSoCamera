package com.andoso.camera

import android.content.SharedPreferences

/** Onde a pessoa está fotografando à noite: muda toda a receita do Astro. */
enum class SkyPlace(val title: String) { CIDADE("Cidade"), ESCURO("Céu escuro") }

/** Cena do timelapse: escolhe intervalo e exposição. */
enum class TlScene(val title: String, val interval: Float, val lockAe: Boolean) {
    NUVENS("Nuvens", 2f, true),
    MOVIMENTO("Pessoas e trânsito", 1f, true),
    POR_DO_SOL("Pôr do sol → noite", 5f, false),
    LENTO("Sombra e luz", 10f, true)
}

/**
 * Receitas recomendadas de cada modo para o Edge 60 Pro (principal 24 mm f/1.8, grande-angular f/2.0,
 * tele 73 mm f/2.0). Cada modo abre com elas; se a pessoa mudar algo, o modo passa a usar e guardar
 * os ajustes dela até tocar em "Restaurar recomendado".
 */
object Recipes {

    /** Lente que a receita usa. */
    enum class Lens { WIDE, MAIN, TELE }

    private const val S = 1_000_000_000L

    fun lens(m: Mode, s: Settings): Lens = when (m) {
        Mode.CAMINHADA -> Lens.WIDE
        Mode.LUA -> Lens.TELE
        Mode.ASTRO -> when (s.astroSub) {
            AstroSub.RASTRO, AstroSub.METEOROS -> Lens.WIDE
            else -> Lens.MAIN
        }
        else -> Lens.MAIN
    }

    /** Coloca a receita recomendada do modo em [s]. */
    fun apply(s: Settings, m: Mode, caps: Caps?) {
        when (m) {
            Mode.AUTO -> { s.autoVideo = false; s.evIndex = 0; s.timerSec = 0 }
            Mode.PRO -> {
                s.proIso = null; s.proExposureNs = null; s.proFocusDiopters = null
                s.proWb = WbPreset.AUTO; s.evIndex = 0; s.proRaw = false; s.timerSec = 0
            }
            Mode.CAMINHADA -> {
                // 4K 30 estável: o aparelho grava 4K a 30 fps; estabilização ligada
                s.walkColor = 0; s.walkGyroflow = false
                s.walkUhd = caps?.supportsUhd() ?: true; s.walk60 = false
            }
            Mode.PAISAGEM -> { s.landHdr = true; s.landInfinity = true; s.level = true; s.timerSec = 0 }
            Mode.TIMELAPSE -> {
                s.tlScene = TlScene.NUVENS
                s.tlIntervalSec = s.tlScene.interval; s.tlLockAe = s.tlScene.lockAe; s.tlUhd = true
            }
            Mode.ASTRO -> applyAstro(s, caps)
            Mode.LUA -> {
                // Lua é muito clara: ISO baixo e obturador rápido, várias fotos e fica com as mais nítidas
                s.moonIso = 100; s.moonExposureNs = 2_000_000L; s.moonFrames = 30
                s.moonKeepPct = 25; s.timerSec = 3
            }
        }
    }

    private fun applyAstro(s: Settings, caps: Caps?) {
        val city = s.skyPlace == SkyPlace.CIDADE
        s.astroGapSec = 0f; s.astroFast = true; s.astroRaw = true
        s.astroLightPollution = city; s.astroStretch = true
        s.astroTrailTail = false; s.astroSaveDng = false; s.astroHalfRes = false
        s.astroWb = WbPreset.NOITE; s.astroNoiseReductionOff = true
        s.astroHorizon = 0.65f; s.astroHorizonAuto = true
        s.timerSec = 3                      // o toque no botão não treme a primeira foto
        s.meteorMinutes = 60; s.meteorSens = 1
        when (s.astroSub) {
            // Quadros longos (a trava de 1/3 s não segura): na lente principal as estrelas ficam pontuais até ~22 s.
            // Cidade: 10 s a ISO 800, 24 quadros (4 min). Escuro: 15 s a ISO 1600, 36 quadros (9 min).
            AstroSub.CEU -> if (city) set(s, 10, 800, 24) else set(s, 15, 1600, 36)
            AstroSub.RASTRO -> if (city) set(s, 10, 400, 180) else set(s, 20, 800, 120)
            AstroSub.TIMELAPSE -> if (city) set(s, 4, 800, 240) else set(s, 15, 1600, 240)
            AstroSub.METEOROS -> if (city) set(s, 4, 800, s.astroFrames) else set(s, 10, 1600, s.astroFrames)
        }
        // Este aparelho limita cada exposição (no Edge 60 Pro: 1/3 s). Aí a receita troca tempo por quantidade:
        // fluxo contínuo, muitos quadros e ISO mais alto (o empilhamento tira o ruído).
        val c = caps ?: return
        if (s.astroExposureNs > c.maxExposureNs) {
            val list = Fmt.shutterList(c.minExposureNs, c.maxExposureNs)
            s.astroExposureNs = list.lastOrNull() ?: c.maxExposureNs
            val fast = c.maxExposureNs < 2 * S && (s.astroSub == AstroSub.CEU || s.astroSub == AstroSub.RASTRO)
            when (s.astroSub) {
                AstroSub.CEU -> { s.astroIso = if (city) 1600 else 3200; s.astroFrames = if (fast) (if (city) 540 else 1350) else 150 }
                AstroSub.RASTRO -> { s.astroIso = if (city) 800 else 1600; s.astroFrames = if (fast) (if (city) 2700 else 5400) else 900 }
                AstroSub.TIMELAPSE -> { s.astroIso = if (city) 1600 else 3200 }
                AstroSub.METEOROS -> { s.astroIso = if (city) 1600 else 3200 }
            }
        }
    }

    private fun set(s: Settings, sec: Int, iso: Int, frames: Int) {
        s.astroExposureNs = sec * S; s.astroIso = iso; s.astroFrames = frames
    }

    // ------------------------------------------------------------------ o que cada modo guarda

    private class F(val key: String, val get: (Settings) -> String, val set: (Settings, String) -> Unit)

    private fun i(k: String, g: (Settings) -> Int, st: (Settings, Int) -> Unit) = F(k, { g(it).toString() }, { s, v -> v.toIntOrNull()?.let { st(s, it) } })
    private fun l(k: String, g: (Settings) -> Long, st: (Settings, Long) -> Unit) = F(k, { g(it).toString() }, { s, v -> v.toLongOrNull()?.let { st(s, it) } })
    private fun f(k: String, g: (Settings) -> Float, st: (Settings, Float) -> Unit) = F(k, { g(it).toString() }, { s, v -> v.toFloatOrNull()?.let { st(s, it) } })
    private fun b(k: String, g: (Settings) -> Boolean, st: (Settings, Boolean) -> Unit) = F(k, { g(it).toString() }, { s, v -> st(s, v == "true") })

    private val timer = i("timer", { it.timerSec }, { s, v -> s.timerSec = v })

    private fun fields(m: Mode): List<F> = when (m) {
        Mode.AUTO -> listOf(b("video", { it.autoVideo }, { s, v -> s.autoVideo = v }), timer)
        Mode.PRO -> listOf(
            F("iso", { it.proIso?.toString() ?: "" }, { s, v -> s.proIso = v.toIntOrNull() }),
            F("sh", { it.proExposureNs?.toString() ?: "" }, { s, v -> s.proExposureNs = v.toLongOrNull() }),
            F("focus", { it.proFocusDiopters?.toString() ?: "" }, { s, v -> s.proFocusDiopters = v.toFloatOrNull() }),
            F("wb", { it.proWb.name }, { s, v -> WbPreset.values().firstOrNull { it.name == v }?.let { s.proWb = it } }),
            b("raw", { it.proRaw }, { s, v -> s.proRaw = v }), timer)
        Mode.CAMINHADA -> listOf(
            i("color", { it.walkColor }, { s, v -> s.walkColor = v }),
            b("gyro", { it.walkGyroflow }, { s, v -> s.walkGyroflow = v }),
            b("uhd", { it.walkUhd }, { s, v -> s.walkUhd = v }),
            b("60", { it.walk60 }, { s, v -> s.walk60 = v }))
        Mode.PAISAGEM -> listOf(
            b("hdr", { it.landHdr }, { s, v -> s.landHdr = v }),
            b("inf", { it.landInfinity }, { s, v -> s.landInfinity = v }),
            b("level", { it.level }, { s, v -> s.level = v }), timer)
        Mode.TIMELAPSE -> listOf(
            F("scene", { it.tlScene.name }, { s, v -> TlScene.values().firstOrNull { it.name == v }?.let { s.tlScene = it } }),
            f("int", { it.tlIntervalSec }, { s, v -> s.tlIntervalSec = v }),
            b("lock", { it.tlLockAe }, { s, v -> s.tlLockAe = v }),
            b("uhd", { it.tlUhd }, { s, v -> s.tlUhd = v }))
        Mode.ASTRO -> listOf(
            l("exp", { it.astroExposureNs }, { s, v -> s.astroExposureNs = v }),
            i("iso", { it.astroIso }, { s, v -> s.astroIso = v }),
            i("frames", { it.astroFrames }, { s, v -> s.astroFrames = v }),
            f("gap", { it.astroGapSec }, { s, v -> s.astroGapSec = v }),
            f("hor", { it.astroHorizon }, { s, v -> s.astroHorizon = v }),
            b("hauto", { it.astroHorizonAuto }, { s, v -> s.astroHorizonAuto = v }),
            b("lp", { it.astroLightPollution }, { s, v -> s.astroLightPollution = v }),
            b("str", { it.astroStretch }, { s, v -> s.astroStretch = v }),
            b("tail", { it.astroTrailTail }, { s, v -> s.astroTrailTail = v }),
            b("dng", { it.astroSaveDng }, { s, v -> s.astroSaveDng = v }),
            b("half", { it.astroHalfRes }, { s, v -> s.astroHalfRes = v }),
            F("wb", { it.astroWb.name }, { s, v -> WbPreset.values().firstOrNull { it.name == v }?.let { s.astroWb = it } }),
            b("nr", { it.astroNoiseReductionOff }, { s, v -> s.astroNoiseReductionOff = v }),
            b("fast", { it.astroFast }, { s, v -> s.astroFast = v }),
            b("raw", { it.astroRaw }, { s, v -> s.astroRaw = v }),
            i("mmin", { it.meteorMinutes }, { s, v -> s.meteorMinutes = v }),
            i("msens", { it.meteorSens }, { s, v -> s.meteorSens = v }), timer)
        Mode.LUA -> listOf(
            i("frames", { it.moonFrames }, { s, v -> s.moonFrames = v }),
            i("iso", { it.moonIso }, { s, v -> s.moonIso = v }),
            l("exp", { it.moonExposureNs }, { s, v -> s.moonExposureNs = v }),
            i("keep", { it.moonKeepPct }, { s, v -> s.moonKeepPct = v }), timer)
    }

    /** Chave do modo nas preferências (o Astro tem uma por tipo de foto e lugar). */
    fun slot(m: Mode, s: Settings) = if (m == Mode.ASTRO) "ASTRO_${s.astroSub.name}_${s.skyPlace.name}" else m.name

    fun fingerprint(s: Settings, m: Mode): String = fields(m).joinToString("|") { it.key + "=" + it.get(s) }

    /** true quando os ajustes atuais do modo são diferentes da receita. */
    fun isCustom(s: Settings, m: Mode, caps: Caps?): Boolean {
        val ref = Settings().also {
            it.astroSub = s.astroSub; it.skyPlace = s.skyPlace; it.tlScene = s.tlScene
            apply(it, m, caps)
            if (m == Mode.TIMELAPSE) { it.tlScene = s.tlScene; it.tlIntervalSec = s.tlScene.interval; it.tlLockAe = s.tlScene.lockAe }
        }
        return fingerprint(ref, m) != fingerprint(s, m)
    }

    fun save(p: SharedPreferences, s: Settings, m: Mode, custom: Boolean) {
        val e = p.edit()
        val k = "rc_" + slot(m, s)
        if (custom) e.putString(k, fingerprint(s, m)) else e.remove(k)
        e.apply()
    }

    /** Carrega os ajustes guardados do modo; false se não há (então vale a receita). */
    fun load(p: SharedPreferences, s: Settings, m: Mode): Boolean {
        val raw = p.getString("rc_" + slot(m, s), null) ?: return false
        val map = raw.split("|").mapNotNull { val i = it.indexOf('='); if (i > 0) it.substring(0, i) to it.substring(i + 1) else null }.toMap()
        for (fl in fields(m)) map[fl.key]?.let { fl.set(s, it) }
        return true
    }

    /** Por que a receita é assim (mostrado no "?"). */
    fun why(m: Mode, s: Settings): String = when (m) {
        Mode.AUTO -> "Recomendado: tudo automático, sem timer. Bom para o dia a dia."
        Mode.PRO -> "Recomendado: começa em automático. Mexa em ISO, obturador e foco pela linha rápida."
        Mode.CAMINHADA -> "Recomendado: 4K a 30 fps, estabilização ligada e cor normal, na lente grande-angular. " +
            "Com estabilização o vídeo fica melhor com obturador rápido, por isso a exposição fica no automático."
        Mode.PAISAGEM -> "Recomendado: lente principal (a mais nítida), HDR de 3 fotos e foco no infinito."
        Mode.TIMELAPSE -> "Intervalo pela cena: pessoas e trânsito 1 s, nuvens 2 s, pôr do sol até a noite 5 s " +
            "(com exposição livre para acompanhar a luz), sombras e luz 10 s."
        Mode.ASTRO -> "Seu celular segura cada foto no máximo 1/3 s (limite da Motorola). Por isso o app grava em fluxo contínuo, " +
            "junta centenas de quadros e usa ISO mais alto: o empilhamento tira o ruído.\n\n" + if (s.skyPlace == SkyPlace.CIDADE)
            "Cidade: fotos curtas com ISO baixo e muitas fotos. Assim o brilho laranja da cidade não estoura o céu " +
                "e o app junta tudo para tirar o ruído. O app acha a linha do horizonte sozinho (dá para desligar em Ajustes). " +
                "Timer de 3 s para o toque não tremer. Use apoio e limpe a lente: gordura faz riscos nas luzes."
        else
            "Céu escuro: lente principal (f/1.8), fotos de até 15–20 s (mais que isso as estrelas viram traço) com ISO 1600 " +
                "e cerca de 30 fotos empilhadas. Rastro e meteoros usam a grande-angular, que pega mais céu."
        Mode.LUA -> "Recomendado: lente tele 3x, ISO 100 e 1/500 s (a Lua é muito clara), 30 fotos e o app fica com as 25% mais nítidas. " +
            "Fica mais bonito no fim da tarde, com o céu ainda um pouco claro."
    }
}
