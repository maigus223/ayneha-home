// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 MAIGUS

package com.maigus.ayneha.app

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Met à jour la copie locale du site, même avec une connexion faible :
 *  - seuls les fichiers qui ont changé sont téléchargés (une empreinte par fichier dans manifest.json) ;
 *  - ce qui est déjà téléchargé est gardé : après une coupure, on reprend là où on s'est arrêté ;
 *  - la copie affichée n'est remplacée qu'à la fin, d'un seul coup.
 *
 * Aucune dépendance à Android, pour être testé sur ordinateur (voir SiteSyncTest).
 */
class SiteSync(
    /** Dossier privé de l'application ; la copie affichée est dans « site ». */
    private val racine: File,
    private val adresse: String,
    private val essais: Int = 3,
    private val attenteMs: Long = 1_500,
) {
    sealed class Resultat {
        object DejaAJour : Resultat()
        object MisAJour : Resultat()
        /** [faits] fichiers déjà gardés sur [total] : la suite au prochain essai. */
        data class Interrompu(val faits: Int, val total: Int) : Resultat()
    }

    private val site = File(racine, "site")
    private val partiel = File(racine, "site_partiel")

    fun synchroniser(progression: (faits: Int, total: Int) -> Unit = { _, _ -> }): Resultat {
        val texte = lireTexte("$MANIFESTE?t=${System.currentTimeMillis() / 60_000}") ?: return Resultat.Interrompu(0, 0)
        val distant = try { JSONObject(texte) } catch (e: Exception) { return Resultat.Interrompu(0, 0) }
        val version = distant.optString("version")
        val liste = distant.optJSONArray("files") ?: return Resultat.Interrompu(0, 0)
        val versionLocale = lireVersion(site)
        // Versions = horodatages AAAAMMJJhhmmss : jamais de retour à un site plus ancien
        if (version.isEmpty() || (versionLocale != null && version <= versionLocale)) return Resultat.DejaAJour

        val empreintes = distant.optJSONObject("empreintes")
        val chemins = (0 until liste.length()).map { liste.getString(it) }.filter { sur(it) }
        // Site sans empreintes : tout est considéré comme nouveau, mais la reprise fonctionne quand même
        fun cle(chemin: String) = empreintes?.optString(chemin)?.takeIf { it.matches(HEXA) } ?: sha("$version/$chemin")

        val locales = lireManifeste(site)?.optJSONObject("empreintes")
        val change = chemins.filter { locales?.optString(it) != cle(it) || !File(site, it).isFile }

        // Restes d'un ancien essai qui ne servent plus
        val utiles = change.map { cle(it) }.toSet()
        partiel.mkdirs()
        partiel.listFiles()?.forEach { if (it.name !in utiles) it.delete() }

        val total = change.size
        val aFaire = change.filter { !File(partiel, cle(it)).isFile }
        val faits = AtomicInteger(total - aFaire.size)
        val absents = ConcurrentLinkedQueue<String>()
        val coupure = AtomicBoolean(false)
        if (total > 0) progression(faits.get(), total)

        val file = ConcurrentLinkedQueue(aFaire)
        (1..EN_MEME_TEMPS).map {
            thread {
                while (!coupure.get()) {
                    val chemin = file.poll() ?: break
                    when (telecharger(chemin, File(partiel, cle(chemin)))) {
                        Reponse.OK -> progression(faits.incrementAndGet(), total)
                        Reponse.ABSENT -> { absents.add(chemin); progression(faits.incrementAndGet(), total) }
                        Reponse.ECHEC -> coupure.set(true)
                    }
                }
            }
        }.forEach { it.join() }

        // Un fichier isolé que le site ne sert pas ne bloque plus tout ; beaucoup, c'est une panne du site.
        val panne = absents.size > MAX_ABSENTS || absents.any { it == "index.html" }
        if (coupure.get() || panne) return Resultat.Interrompu(faits.get() - absents.size, total)

        return try {
            assembler(chemins, change.toSet(), ::cle, texte, version)
            if (total == 0) Resultat.DejaAJour else Resultat.MisAJour
        } catch (e: IOException) {      // mémoire du téléphone pleine : la copie affichée n'a pas bougé
            File(racine, NOUVEAU).deleteRecursively()
            Resultat.Interrompu(faits.get(), total)
        }
    }

    private fun assembler(chemins: List<String>, change: Set<String>, cle: (String) -> String, manifeste: String, version: String) {
        val nouveau = File(racine, NOUVEAU)
        nouveau.deleteRecursively()
        for (chemin in chemins) {
            val recu = File(partiel, cle(chemin))
            val source = if (chemin in change && recu.isFile) recu else File(site, chemin)
            if (source.isFile) source.copyTo(File(nouveau, chemin), overwrite = true)
        }
        File(nouveau, MANIFESTE).writeText(manifeste)
        File(nouveau, VERSION).writeText(version)
        echanger(site, nouveau)
        partiel.deleteRecursively()
    }

    private enum class Reponse { OK, ABSENT, ECHEC }

    private fun telecharger(chemin: String, dest: File): Reponse {
        repeat(essais) { n ->
            if (n > 0) Thread.sleep(attenteMs * n)
            val morceau = File(dest.path + ".part-" + Thread.currentThread().id)
            try {
                val c = ouvrir(chemin.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") } + "?e=" + dest.name)
                try {
                    when (c.responseCode) {
                        200 -> {
                            val annonce = c.contentLength
                            val recu = c.inputStream.use { e -> morceau.outputStream().use { s -> e.copyTo(s) } }
                            // Fichier coupé au milieu : jamais gardé
                            if (annonce >= 0 && recu != annonce.toLong()) throw IOException("fichier incomplet")
                            if (morceau.renameTo(dest) || dest.isFile) return Reponse.OK
                        }
                        404, 410 -> return Reponse.ABSENT
                    }
                } finally { c.disconnectSiErreur() }
            } catch (e: IOException) {
                // coupure : nouvel essai
            } finally { morceau.delete() }
        }
        return Reponse.ECHEC
    }

    private fun HttpURLConnection.disconnectSiErreur() { if (responseCodeOuZero() != 200) disconnect() }
    private fun HttpURLConnection.responseCodeOuZero() = try { responseCode } catch (e: IOException) { 0 }

    private fun lireTexte(chemin: String): String? {
        repeat(essais) { n ->
            if (n > 0) Thread.sleep(attenteMs * n)
            try {
                val c = ouvrir(chemin)
                if (c.responseCode == 200) return c.inputStream.bufferedReader().use { it.readText() }
            } catch (e: IOException) { }
        }
        return null
    }

    private fun ouvrir(chemin: String) = (URL(adresse + chemin).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 20_000
        useCaches = false
    }

    companion object {
        const val MANIFESTE = "manifest.json"
        const val VERSION = "version.txt"
        private const val NOUVEAU = "site_update_tmp"
        private const val EN_MEME_TEMPS = 4
        private const val MAX_ABSENTS = 5
        private val HEXA = Regex("[0-9a-f]{8,64}")

        /** Chemin qui reste dans le dossier du site. */
        internal fun sur(chemin: String) =
            chemin.isNotEmpty() && !chemin.startsWith("/") && '\\' !in chemin && chemin.split('/').none { it.isEmpty() || it == ".." || it == "." }

        private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)

        fun lireVersion(dossier: File): String? =
            try { File(dossier, VERSION).readText().trim().ifEmpty { null } } catch (e: IOException) { null }

        fun lireManifeste(dossier: File): JSONObject? =
            try { JSONObject(File(dossier, MANIFESTE).readText()) } catch (e: Exception) { null }

        /** Remplace [actuel] par [nouveau]. */
        fun echanger(actuel: File, nouveau: File) {
            val ancien = File(actuel.parentFile, "${actuel.name}_old")
            ancien.deleteRecursively()
            if (actuel.exists()) actuel.renameTo(ancien)
            if (!nouveau.renameTo(actuel)) {
                nouveau.copyRecursively(actuel, overwrite = true)
                nouveau.deleteRecursively()
            }
            ancien.deleteRecursively()
        }
    }
}
