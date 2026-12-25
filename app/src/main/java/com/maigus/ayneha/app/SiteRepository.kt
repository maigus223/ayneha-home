// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 MAIGUS

package com.maigus.ayneha.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Gère le site « hors ligne d'abord » :
 *  1) au premier lancement, copie le site embarqué dans l'APK (app/src/main/assets/site/) vers le
 *     stockage interne : c'est cette copie qui est servie à la WebView, jamais les assets directement ;
 *  2) quand il y a du réseau, télécharge ce qui a changé sur ayneha.org (voir SiteSync).
 */
object SiteRepository {

    // Racine du site en ligne. Son manifest.json est produit par le générateur du site (_src/build.py).
    const val REMOTE_BASE_URL = "https://ayneha.org/"

    fun localSiteDir(context: Context): File = File(context.filesDir, "site")

    /**
     * Copie le site embarqué vers le stockage interne au premier lancement, ou s'il est plus récent que
     * la copie locale, ou si cette copie vient d'une ancienne version de l'application (sans empreintes) :
     * les mises à jour suivantes ne téléchargent alors que ce qui a changé.
     */
    suspend fun ensureBootstrapped(context: Context) = withContext(Dispatchers.IO) {
        val local = localSiteDir(context)
        val versionLocale = SiteSync.lireVersion(local)
        val versionEmbarquee = try {
            context.assets.open("site/${SiteSync.VERSION}").bufferedReader().use { it.readText().trim() }
        } catch (e: Exception) { null }

        val copier = versionLocale == null || !File(local, "index.html").isFile ||
            (versionEmbarquee != null && versionEmbarquee > versionLocale) ||
            SiteSync.lireManifeste(local)?.has("empreintes") != true

        if (copier) {
            val tmp = File(context.filesDir, "site_bootstrap_tmp")
            tmp.deleteRecursively()
            tmp.mkdirs()
            copyAssetDir(context, "site", tmp)
            SiteSync.echanger(local, tmp)
        }
    }

    /** Met à jour la copie locale. [progression] est appelé hors du fil principal. */
    suspend fun mettreAJour(context: Context, progression: (Int, Int) -> Unit): SiteSync.Resultat =
        withContext(Dispatchers.IO) {
            try {
                SiteSync(context.filesDir, REMOTE_BASE_URL).synchroniser(progression)
            } catch (e: Exception) {
                SiteSync.Resultat.Interrompu(0, 0)
            }
        }

    private fun copyAssetDir(context: Context, assetPath: String, destDir: File) {
        val children = context.assets.list(assetPath) ?: emptyArray()
        if (children.isEmpty()) {
            destDir.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                destDir.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        destDir.mkdirs()
        for (child in children) copyAssetDir(context, "$assetPath/$child", File(destDir, child))
    }
}
