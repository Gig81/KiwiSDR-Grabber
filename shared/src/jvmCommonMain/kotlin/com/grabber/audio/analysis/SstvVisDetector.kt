package com.grabber.audio.analysis

import kotlin.math.PI
import kotlin.math.cos

/**
 * Rilevatore dell'intestazione VIS dell'SSTV: due toni guida a 1900 Hz da 300 ms separati da
 * una pausa a 1200 Hz, bit di start a 1200 Hz, 7 bit di dati (dal meno significativo) e un bit di
 * parità pari a 1100 Hz (1) o 1300 Hz (0), bit di stop a 1200 Hz; ogni bit dura 30 ms.
 *
 * L'audio è diviso in blocchi da 10 ms; per ogni blocco i filtri di Goertzel a 1100/1200/1300/1900 Hz
 * (ortogonali a 12 kHz, distanti 100 Hz) danno la quota di energia di ciascun tono. Si cerca un bit
 * di start preceduto da almeno 450 ms di tono guida negli ultimi 620 ms e poi si leggono i 10 bit
 * sul blocco centrale di ciascuno.
 */
class SstvVisDetector {
    /** Intestazione letta: [code] è il codice VIS (7 bit). */
    data class Vis(val code: Int) {
        val modeName: String? get() = MODE_NAMES[code]
    }

    private var sampleRate = 0
    private var blockSize = 0
    private val tones = doubleArrayOf(1100.0, 1200.0, 1300.0, 1900.0)
    private var coefficients = DoubleArray(4)
    private val s1 = DoubleArray(4)
    private val s2 = DoubleArray(4)
    private var energy = 0.0
    private var inBlock = 0

    // Storico circolare dei blocchi: quota di energia per tono ed etichetta del tono dominante.
    private val shares = Array(HISTORY) { DoubleArray(4) }
    private val labels = IntArray(HISTORY) { NONE }
    private var blocks = 0L
    private var cooldown = 0

    fun reset() {
        s1.fill(0.0)
        s2.fill(0.0)
        energy = 0.0
        inBlock = 0
        labels.fill(NONE)
        blocks = 0
        cooldown = 0
    }

    /** Elabora campioni; restituisce l'intestazione se si è appena conclusa una VIS valida. */
    fun process(samples: FloatArray, count: Int, rate: Int): Vis? {
        if (rate != sampleRate) setup(rate)
        var found: Vis? = null
        for (i in 0 until count) {
            val x = samples[i].toDouble()
            energy += x * x
            for (t in 0 until 4) {
                val s0 = x + coefficients[t] * s1[t] - s2[t]
                s2[t] = s1[t]
                s1[t] = s0
            }
            if (++inBlock == blockSize) {
                endBlock()
                check()?.let { found = it }
            }
        }
        return found
    }

    private fun setup(rate: Int) {
        sampleRate = rate
        blockSize = (rate / 100).coerceAtLeast(16)
        coefficients = DoubleArray(4) { 2 * cos(2 * PI * tones[it] / rate) }
        reset()
    }

    private fun endBlock() {
        val slot = (blocks % HISTORY).toInt()
        val share = shares[slot]
        var best = NONE
        var bestShare = 0.0
        for (t in 0 until 4) {
            val power = s1[t] * s1[t] + s2[t] * s2[t] - coefficients[t] * s1[t] * s2[t]
            // Tono puro: potenza di Goertzel = (A·N/2)², energia del blocco = A²·N/2 → quota 1.
            share[t] = if (energy > 1e-12) power * 2 / (blockSize * energy) else 0.0
            if (share[t] > bestShare) {
                bestShare = share[t]
                best = t
            }
        }
        labels[slot] = if (bestShare >= MIN_SHARE) best else NONE
        blocks++
        s1.fill(0.0)
        s2.fill(0.0)
        energy = 0.0
        inBlock = 0
    }

    private fun label(block: Long) = labels[(block % HISTORY).toInt()]
    private fun share(block: Long, tone: Int) = shares[(block % HISTORY).toInt()][tone]

    /** Verifica se il blocco di 29 blocchi fa è l'inizio di un bit di start dopo il tono guida. */
    private fun check(): Vis? {
        if (cooldown > 0) {
            cooldown--
            return null
        }
        val j = blocks - 1 - 28
        if (j < LEADER_SPAN + 2) return null
        if (label(j) != T1200) return null
        if (label(j - 1) != T1900 && !(label(j - 1) == NONE && label(j - 2) == T1900)) return null
        var leader = 0
        for (b in j - LEADER_SPAN until j) if (label(b) == T1900) leader++
        if (leader < MIN_LEADER_BLOCKS) return null
        // Start (slot 0) e stop (slot 9) a 1200 Hz, letti sul blocco centrale del bit.
        if (label(j + 1) != T1200 || label(j + 28) != T1200) return null
        var code = 0
        var ones = 0
        for (k in 1..8) {
            val mid = j + 3 * k + 1
            val one = share(mid, T1100)
            val zero = share(mid, T1300)
            if (maxOf(one, zero) < MIN_SHARE || maxOf(one, zero) < 2 * minOf(one, zero)) return null
            val bit = if (one > zero) 1 else 0
            ones += bit
            if (k <= 7) code = code or (bit shl (k - 1))
        }
        if (ones % 2 != 0) return null // parità pari sui 7 bit di dati più il bit di parità
        cooldown = 40
        return Vis(code)
    }

    companion object {
        private const val T1100 = 0
        private const val T1200 = 1
        private const val T1300 = 2
        private const val T1900 = 3
        private const val NONE = -1
        private const val HISTORY = 128
        private const val MIN_SHARE = 0.4
        private const val LEADER_SPAN = 62
        private const val MIN_LEADER_BLOCKS = 45

        private val MODE_NAMES = mapOf(
            8 to "Robot 36", 12 to "Robot 72", 44 to "Martin 1", 40 to "Martin 2",
            60 to "Scottie 1", 56 to "Scottie 2", 76 to "Scottie DX",
            93 to "PD 50", 99 to "PD 90", 95 to "PD 120", 98 to "PD 160", 96 to "PD 180", 97 to "PD 240", 94 to "PD 290",
            113 to "Pasokon P3", 114 to "Pasokon P5", 115 to "Pasokon P7"
        )
    }
}
