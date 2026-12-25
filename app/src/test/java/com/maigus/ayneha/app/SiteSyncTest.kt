// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 MAIGUS

package com.maigus.ayneha.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Un petit site local joue le rôle de ayneha.org, avec des coupures. */
class SiteSyncTest {
    private lateinit var serveur: ServerSocket
    private lateinit var dossier: File
    private val enLigne = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var version = "20260101000000"
    private var avecEmpreintes = true
    private val demandes = ConcurrentLinkedQueue<String>()
    private val absents = HashSet<String>()
    /** Nombre de réponses avant la coupure du réseau ; négatif : pas de coupure. */
    private val credit = AtomicInteger(-1)

    @Before fun preparer() {
        dossier = Files.createTempDirectory("home").toFile()
        serveur = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (true) { val c = try { serveur.accept() } catch (e: Exception) { break }; thread(isDaemon = true) { c.use { repondre(it) } } }
        }
        (1..40).forEach { enLigne["pages/p$it.html"] = "page $it" }
        enLigne["index.html"] = "accueil"
    }

    @After fun ranger() { serveur.close(); dossier.deleteRecursively() }

    private fun repondre(c: Socket) {
        val lecteur = c.getInputStream().bufferedReader()
        val chemin = lecteur.readLine().split(' ')[1].substringBefore('?').removePrefix("/")
        while (!lecteur.readLine().isNullOrEmpty()) { }
        fun rep(code: Int, texte: String, annonce: Int = texte.toByteArray().size) =
            c.getOutputStream().run { write("HTTP/1.1 $code X\r\nContent-Length: $annonce\r\nConnection: close\r\n\r\n$texte".toByteArray()); flush() }
        if (chemin == "manifest.json") return rep(200, manifeste())
        demandes += chemin
        val coupe = synchronized(credit) { if (credit.get() > 0) { credit.decrementAndGet(); false } else credit.get() == 0 }
        if (coupe) return rep(200, "debut", annonce = 1000)            // coupure au milieu du fichier
        val contenu = enLigne[chemin]
        if (contenu == null || chemin in absents) rep(404, "absent") else rep(200, contenu)
    }
    private fun manifeste() = JSONObject().apply {
        put("version", version); put("files", JSONArray(enLigne.keys.sorted()))
        if (avecEmpreintes) put("empreintes", JSONObject(enLigne.mapValues { "%08x%08x".format(it.value.hashCode(), it.key.hashCode()) }))
    }.toString()
    private fun sync() = SiteSync(dossier, "http://127.0.0.1:${serveur.localPort}/", essais = 2, attenteMs = 1)
    private fun local(c: String) = File(dossier, "site/$c")

    @Test fun seulementCeQuiAChange() {
        assertEquals(SiteSync.Resultat.MisAJour, sync().synchroniser())
        assertEquals(41, demandes.size); demandes.clear()
        assertEquals(SiteSync.Resultat.DejaAJour, sync().synchroniser())
        assertEquals(0, demandes.size)
        version = "20260102000000"; enLigne["pages/p7.html"] = "page 7 nouvelle"; enLigne["neuf.html"] = "neuf"; enLigne.remove("pages/p9.html")
        assertEquals(SiteSync.Resultat.MisAJour, sync().synchroniser())
        assertEquals(setOf("pages/p7.html", "neuf.html"), demandes.toSet())
        assertEquals("page 7 nouvelle", local("pages/p7.html").readText()); assertEquals("page 8", local("pages/p8.html").readText())
        assertFalse(local("pages/p9.html").exists())
    }

    @Test fun repriseApresCoupures() {
        assertEquals(SiteSync.Resultat.MisAJour, sync().synchroniser())
        version = "20260103000000"; (1..40).forEach { enLigne["pages/p$it.html"] = "v2 page $it" }
        credit.set(15)
        val r = sync().synchroniser() as SiteSync.Resultat.Interrompu
        assertEquals(40, r.total); assertEquals(15, r.faits)
        assertEquals("la copie affichée ne bouge pas", "page 1", local("pages/p1.html").readText())
        credit.set(10)
        assertEquals(25, (sync().synchroniser() as SiteSync.Resultat.Interrompu).faits)
        credit.set(-1); demandes.clear()
        val vus = ConcurrentLinkedQueue<Int>()
        assertEquals(SiteSync.Resultat.MisAJour, sync().synchroniser { f, _ -> vus += f })
        assertEquals("les 25 déjà reçus ne sont pas redemandés", 15, demandes.size)
        assertEquals(25, vus.first())
        (1..40).forEach { assertEquals("v2 page $it", local("pages/p$it.html").readText()) }
        assertFalse(File(dossier, "site_partiel").exists())
    }

    @Test fun unFichierAbsentNeBloquePas() {
        absents += "pages/p3.html"
        assertEquals(SiteSync.Resultat.MisAJour, sync().synchroniser())
        assertTrue(local("pages/p4.html").exists()); assertFalse(local("pages/p3.html").exists())
        version = "20260104000000"; enLigne["index.html"] = "accueil 2"; absents += "index.html"
        assertTrue(sync().synchroniser() is SiteSync.Resultat.Interrompu)
        assertEquals("accueil", local("index.html").readText())
    }

    @Test fun ancienSiteSansEmpreintes() {
        avecEmpreintes = false; credit.set(20)
        assertEquals(20, (sync().synchroniser() as SiteSync.Resultat.Interrompu).faits)
        credit.set(-1); demandes.clear()
        assertEquals(SiteSync.Resultat.MisAJour, sync().synchroniser()); assertEquals(21, demandes.size)
    }

    @Test fun jamaisDeRetourEnArriere() {
        sync().synchroniser(); version = "20250101000000"; enLigne["index.html"] = "vieux"
        assertEquals(SiteSync.Resultat.DejaAJour, sync().synchroniser()); assertEquals("accueil", local("index.html").readText())
        assertFalse(SiteSync.sur("../x")); assertFalse(SiteSync.sur("/x")); assertTrue(SiteSync.sur("a/b.html"))
    }

    @Test fun siteInjoignable() {
        serveur.close()
        assertEquals(SiteSync.Resultat.Interrompu(0, 0), sync().synchroniser())
    }
}
