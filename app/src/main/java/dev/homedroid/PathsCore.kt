package dev.homedroid

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/** Pure symlink maintenance helpers for [Paths], kept Android-free for JVM tests. */
object PathsCore {
    /** The bare page earlier versions wrote; replaced only while the user has not edited it. */
    const val OLD_INDEX =
        "<!doctype html><title>Homedroid</title><h1>It works!</h1>" +
            "<p>Served by Caddy from an Android phone. Edit ~/www over SFTP.</p>\n"

    /** First page of ~/www. It can be public through a tunnel, so it holds nothing about the phone. */
    val WELCOME_PAGE = """
        <!doctype html>
        <html lang="fr">
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Homedroid</title>
        <style>
        :root{color-scheme:light dark}
        body{font:17px/1.55 system-ui,sans-serif;max-width:36rem;margin:auto;padding:12vh 20px;color:light-dark(#14251d,#e8f1ec);background:light-dark(#f4f8f6,#0f1713)}
        h1{font-size:2rem;line-height:1.15}
        a{display:block;margin:1.5rem 0;padding:14px 18px;border-radius:12px;text-align:center;font-weight:600;text-decoration:none;color:#fff;background:#0b6b46}
        a:focus-visible{outline:3px solid #35c48b;outline-offset:3px}
        </style>
        <h1>Votre téléphone est un serveur</h1>
        <p>Cette page est votre site personnel, encore vide. Pour gérer le téléphone et ses modules, ouvrez le panneau de contrôle.</p>
        <a href="http://127.0.0.1:8800">Ouvrir le panneau de contrôle</a>
        <p>Ce bouton marche sur le téléphone lui-même. Depuis un autre appareil, utilisez l'adresse affichée dans l'application Homedroid.</p>
        <p>Pour mettre votre propre site ici, remplacez le fichier <code>index.html</code> du dossier <code>www</code>.</p>
        </html>
    """.trimIndent() + "\n"

    /** Whether ~/www/index.html, holding [current] (null when missing), should become the welcome page. */
    fun needsWelcomePage(current: String?): Boolean = current == null || current == OLD_INDEX

    /**
     * Ensures [link] points to [target], leaving matching symlinks untouched and replacing missing
     * or mismatched symlinks atomically via a temporary sibling symlink.
     *
     * @return `true` if [link] was created or replaced, `false` if it already matched [target].
     */
    fun ensureSymlink(
        link: File,
        target: String,
        readLink: (String) -> String? = ::defaultReadLink,
        createLink: (String, String) -> Unit = ::defaultCreateLink,
        rename: (String, String) -> Unit = ::defaultRename,
    ): Boolean {
        if (readLink(link.path) == target) return false
        val parent = link.parentFile ?: throw IllegalArgumentException("Symlink must have parent directory: ${link.path}")
        val temp = File(parent, ".${link.name}.tmp")
        temp.delete()
        try {
            createLink(target, temp.path)
            rename(temp.path, link.path)
            return true
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    private fun defaultReadLink(path: String): String? = try {
        val p = Paths.get(path)
        if (Files.isSymbolicLink(p)) Files.readSymbolicLink(p).toString() else null
    } catch (_: Exception) {
        null
    }

    private fun defaultCreateLink(target: String, linkPath: String) {
        Files.createSymbolicLink(Paths.get(linkPath), Paths.get(target))
    }

    private fun defaultRename(from: String, to: String) {
        val src = Paths.get(from)
        val dst = Paths.get(to)
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: UnsupportedOperationException) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
