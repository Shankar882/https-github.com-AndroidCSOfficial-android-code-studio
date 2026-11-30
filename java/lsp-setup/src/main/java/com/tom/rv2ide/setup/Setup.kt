/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
*/

package com.tom.rv2ide.setup

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textview.MaterialTextView
import com.tom.rv2ide.editor.ui.IDEEditor
import com.tom.rv2ide.models.Position
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.resources.R.string as CoreStrings
import com.tom.rv2ide.setup.R
import com.tom.rv2ide.setup.servers.AptPackageInstaller
import com.tom.rv2ide.setup.servers.ILanguageServerInstaller
import com.tom.rv2ide.setup.servers.clang.Clang
import com.tom.rv2ide.setup.servers.kotlin.Kotlin
import com.tom.rv2ide.utils.Environment
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Scans projects for required languages/tools and offers guided IDE installation
 * (supporting both language servers and Termux CLI build dependencies).
 *
 * @author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 */
class Setup(private val context: Context) {

  private data class ToolSpec(
      val id: String,
      val displayName: String,
      val promptMessage: String,
      val isLspServer: Boolean = false,
      val installerFactory: (Context) -> ILanguageServerInstaller,
  )

  private data class PendingInstall(
      val spec: ToolSpec,
      val message: String,
  )

  companion object {
    private val cppExtensions = setOf("c", "cpp", "cc", "cxx", "h", "hpp", "hh", "hxx")
    private val kotlinExtensions = setOf("kt", "kts")
    private val pythonExtensions = setOf("py", "pyw", "pyi")
    private val rustExtensions = setOf("rs")
    private val goExtensions = setOf("go")
    private val autotoolsFiles = setOf("configure.ac", "configure.in", "makefile.am", "autogen.sh")
    private val ignoredScanDirs =
        setOf(".git", ".gradle", ".idea", ".androidide", ".cxx", "build", "node_modules")

    private val missingCommandPatterns =
        listOf(
            Regex("""starting process 'command '([^']+)''"""),
            Regex("""FileNotFoundError:.*'([^']+)'"""),
            Regex("""Cannot run program "([^"]+)".*(?:error=2|No such file)"""),
            Regex(
                """(?:sh|bash|zsh|dash|env|make)(?::\s*[^:\n]+)?:\s*['"]?([A-Za-z0-9._+-]+)['"]?:\s*(?:not found|command not found|No such file)"""
            ),
            Regex("""([A-Za-z0-9._+-]+): command not found"""),
        )

    private val commandToToolId =
        mapOf(
            "clang" to "clang",
            "clang++" to "clang",
            "clangd" to "clang",
            "gcc" to "clang",
            "g++" to "clang",
            "python" to "python",
            "python3" to "python",
            "pip" to "python",
            "pip3" to "python",
            "autoreconf" to "autotools",
            "autoconf" to "autotools",
            "autoheader" to "autotools",
            "automake" to "autotools",
            "aclocal" to "autotools",
            "libtoolize" to "autotools",
            "libtool" to "autotools",
            "m4" to "autotools",
            "cmake" to "cmake",
            "ninja" to "ninja",
            "make" to "make",
            "pkg-config" to "pkg-config",
            "rustc" to "rust",
            "cargo" to "rust",
            "node" to "nodejs",
            "npm" to "nodejs",
            "npx" to "nodejs",
            "go" to "golang",
            "perl" to "perl",
            "ruby" to "ruby",
            "gettext" to "gettext",
            "autopoint" to "gettext",
            "msgfmt" to "gettext",
            "bison" to "bison",
            "flex" to "flex",
            "patch" to "patch",
            "git" to "git",
            "nasm" to "nasm",
            "yasm" to "yasm",
            "meson" to "meson",
            "swig" to "swig",
        )

    private fun aptSpec(
        id: String,
        displayName: String,
        packages: List<String>,
        binaries: List<String> = packages,
        prompt: String =
            "Your project requires $displayName. Would you like to install it now?",
    ): ToolSpec {
      return ToolSpec(
          id = id,
          displayName = displayName,
          promptMessage = prompt,
          isLspServer = false,
          installerFactory = { ctx ->
            AptPackageInstaller(ctx, packages, binaries, displayName)
          },
      )
    }

    private val toolSpecs: Map<String, ToolSpec> =
        listOf(
                ToolSpec(
                    id = "clang",
                    displayName = "Clang Language Server",
                    promptMessage = "",
                    isLspServer = true,
                    installerFactory = { ctx -> Clang(ctx) },
                ),
                ToolSpec(
                    id = "kotlin",
                    displayName = "Kotlin Language Server",
                    promptMessage = "",
                    isLspServer = true,
                    installerFactory = { ctx -> Kotlin(ctx) },
                ),
                aptSpec(
                    id = "python",
                    displayName = "Python",
                    packages = listOf("python"),
                    binaries = listOf("python3"),
                    prompt =
                        "Your project contains Python files or scripts. Would you like to install Python?",
                ),
                aptSpec(
                    id = "autotools",
                    displayName = "Autotools (autoconf, automake, libtool, make, pkg-config)",
                    packages =
                        listOf("autoconf", "automake", "libtool", "m4", "make", "pkg-config"),
                    binaries = listOf("autoreconf", "autoconf", "automake", "libtoolize"),
                    prompt =
                        "Your project uses Autotools (autoreconf/autoconf). Would you like to install the Autotools toolchain?",
                ),
                aptSpec(
                    id = "cmake",
                    displayName = "CMake & Ninja",
                    packages = listOf("cmake", "ninja"),
                    binaries = listOf("cmake"),
                ),
                aptSpec("ninja", "Ninja", listOf("ninja")),
                aptSpec("make", "GNU Make", listOf("make")),
                aptSpec("pkg-config", "pkg-config", listOf("pkg-config")),
                aptSpec(
                    id = "rust",
                    displayName = "Rust (rustc & cargo)",
                    packages = listOf("rust"),
                    binaries = listOf("rustc", "cargo"),
                ),
                aptSpec(
                    id = "nodejs",
                    displayName = "Node.js & npm",
                    packages = listOf("nodejs"),
                    binaries = listOf("node", "npm"),
                ),
                aptSpec(
                    id = "golang",
                    displayName = "Go",
                    packages = listOf("golang"),
                    binaries = listOf("go"),
                ),
                aptSpec("perl", "Perl", listOf("perl")),
                aptSpec("ruby", "Ruby", listOf("ruby")),
                aptSpec(
                    id = "gettext",
                    displayName = "GNU Gettext",
                    packages = listOf("gettext"),
                    binaries = listOf("autopoint", "msgfmt"),
                ),
                aptSpec("bison", "Bison", listOf("bison")),
                aptSpec("flex", "Flex", listOf("flex")),
                aptSpec("patch", "Patch", listOf("patch")),
                aptSpec("git", "Git", listOf("git")),
                aptSpec("nasm", "NASM", listOf("nasm")),
                aptSpec("yasm", "YASM", listOf("yasm")),
                aptSpec("meson", "Meson", listOf("meson")),
                aptSpec("swig", "SWIG", listOf("swig")),
            )
            .associateBy { it.id }

    fun detectMissingToolCommand(line: String): String? {
      for (pattern in missingCommandPatterns) {
        val raw =
            pattern.find(line)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
        val binary = raw.substringAfterLast('/')
        val key = binary.lowercase()
        if (commandToToolId.containsKey(key)) {
          return key
        }
      }
      return null
    }
  }

  private val scope = CoroutineScope(Dispatchers.Main)

  fun scanProjectForLanguageServers(projectDir: File, onComplete: ((Boolean) -> Unit)? = null) {
    scope.launch {
      val pending = withContext(Dispatchers.IO) { detectProjectTools(projectDir) }
      if (pending.isNotEmpty()) {
        showToolPrompts(pending, 0, anyLspInstalled = false, anyInstalled = false) { lspInstalled, _ ->
          onComplete?.invoke(lspInstalled)
        }
      } else {
        onComplete?.invoke(false)
      }
    }
  }

  fun promptMissingTools(commands: Collection<String>, onComplete: ((Boolean) -> Unit)? = null) {
    scope.launch {
      val pending =
          withContext(Dispatchers.IO) {
            val seenIds = LinkedHashSet<String>()
            val items = mutableListOf<PendingInstall>()
            for (rawCmd in commands) {
              val cmd = rawCmd.lowercase()
              val toolId = commandToToolId[cmd] ?: continue
              if (!seenIds.add(toolId)) continue
              val spec = toolSpecs[toolId] ?: continue
              if (!isSpecInstalled(spec)) {
                items.add(
                    PendingInstall(
                        spec = spec,
                        message =
                            "Build failed because '$rawCmd' was not found.\n\nWould you like to install ${spec.displayName}?",
                    )
                )
              }
            }
            items
          }

      if (pending.isNotEmpty()) {
        showToolPrompts(pending, 0, anyLspInstalled = false, anyInstalled = false) { _, anyInstalled ->
          onComplete?.invoke(anyInstalled)
        }
      } else {
        onComplete?.invoke(false)
      }
    }
  }

  private fun detectProjectTools(directory: File): List<PendingInstall> {
    if (!directory.exists() || !directory.isDirectory) {
      return emptyList()
    }

    val detectedIds = LinkedHashSet<String>()
    directory
        .walkTopDown()
        .onEnter { dir -> dir.name !in ignoredScanDirs }
        .forEach { file ->
          if (!file.isFile) return@forEach
          val ext = file.extension.lowercase()
          val nameLower = file.name.lowercase()
          when {
            ext in cppExtensions -> detectedIds.add("clang")
            ext in kotlinExtensions -> detectedIds.add("kotlin")
            ext in pythonExtensions || nameLower == "requirements.txt" || nameLower == "pyproject.toml" ->
                detectedIds.add("python")
            ext in rustExtensions || nameLower == "cargo.toml" -> detectedIds.add("rust")
            ext in goExtensions || nameLower == "go.mod" -> detectedIds.add("golang")
            nameLower == "package.json" -> detectedIds.add("nodejs")
            nameLower in autotoolsFiles -> detectedIds.add("autotools")
            nameLower == "cmakelists.txt" && !hasAndroidSdkCmake() -> detectedIds.add("cmake")
          }
        }

    return detectedIds.mapNotNull { id ->
      val spec = toolSpecs[id] ?: return@mapNotNull null
      if (isSpecInstalled(spec)) return@mapNotNull null
      val msg =
          when (id) {
            "clang" -> context.getString(CoreStrings.project_contians_clang_title)
            "kotlin" -> context.getString(CoreStrings.project_contians_kotlin_title)
            else -> spec.promptMessage
          }
      PendingInstall(spec, msg)
    }
  }

  private fun hasAndroidSdkCmake(): Boolean {
    val cmakeRoot = File(Environment.ANDROID_HOME ?: return false, "cmake")
    return cmakeRoot.isDirectory && !(cmakeRoot.listFiles().isNullOrEmpty())
  }

  private fun isSpecInstalled(spec: ToolSpec): Boolean {
    return try {
      spec.installerFactory(context).isInstalled()
    } catch (_: Exception) {
      false
    }
  }

  private fun showToolPrompts(
      items: List<PendingInstall>,
      index: Int,
      anyLspInstalled: Boolean,
      anyInstalled: Boolean,
      onDone: (Boolean, Boolean) -> Unit,
  ) {
    if (index >= items.size) {
      onDone(anyLspInstalled, anyInstalled)
      return
    }

    val item = items[index]
    showSetupPromptDialog(item) { success ->
      showToolPrompts(
          items = items,
          index = index + 1,
          anyLspInstalled = anyLspInstalled || (success && item.spec.isLspServer),
          anyInstalled = anyInstalled || success,
          onDone = onDone,
      )
    }
  }

  private fun isHostUiUnavailable(): Boolean {
    val activity = context as? android.app.Activity ?: return false
    return activity.isFinishing || activity.isDestroyed
  }

  private fun showSetupPromptDialog(item: PendingInstall, onComplete: (Boolean) -> Unit) {
    if (isHostUiUnavailable()) {
      onComplete(false)
      return
    }
    val dialogView =
        LayoutInflater.from(context).inflate(R.layout.dialog_language_server_setup, null)

    dialogView.findViewById<MaterialTextView>(R.id.tv_title).text =
        if (item.spec.isLspServer) {
          context.getString(CoreStrings.lsp_setup_str)
        } else {
          "Install ${item.spec.displayName}"
        }
    dialogView.findViewById<MaterialTextView>(R.id.tv_message).text = item.message

    val dialog =
        MaterialAlertDialogBuilder(context)
            .setView(dialogView)
            .setCancelable(true)
            .setOnDismissListener { onComplete(false) }
            .create()

    dialogView.findViewById<MaterialButton>(R.id.btn_install).setOnClickListener {
      dialog.setOnDismissListener(null)
      dialog.dismiss()
      installToolSpec(item.spec, onComplete)
    }

    dialogView.findViewById<MaterialButton>(R.id.btn_cancel).setOnClickListener {
      dialog.setOnDismissListener(null)
      dialog.dismiss()
      onComplete(false)
    }

    dialog.show()
  }

  private fun installToolSpec(spec: ToolSpec, onComplete: (Boolean) -> Unit) {
    val progressView =
        LayoutInflater.from(context).inflate(R.layout.dialog_installation_progress, null)

    val titleView = progressView.findViewById<MaterialTextView>(R.id.tv_title)
    val progressIndicator =
        progressView.findViewById<CircularProgressIndicator>(R.id.progress_indicator)
    val outputText = progressView.findViewById<IDEEditor>(R.id.tv_output)
    val copyButton = progressView.findViewById<MaterialButton>(R.id.btn_copy)
    val closeButton = progressView.findViewById<MaterialButton>(R.id.btn_close)

    titleView.text =
        if (spec.isLspServer) {
          context.getString(CoreStrings.installing_lsp)
        } else {
          "Installing ${spec.displayName}"
        }

    val progressDialog =
        MaterialAlertDialogBuilder(context).setView(progressView).setCancelable(false).create()

    val outputBuilder = StringBuilder()
    var installSucceeded = false

    copyButton.visibility = View.GONE
    closeButton.visibility = View.GONE
    outputText.setTextSize(8f)

    copyButton.setOnClickListener {
      val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
      val clip = ClipData.newPlainText("Installation Output", outputBuilder.toString())
      clipboard.setPrimaryClip(clip)
      Toast.makeText(context, "Output copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    closeButton.setOnClickListener {
      progressDialog.dismiss()
      onComplete(installSucceeded)
    }

    progressDialog.show()

    scope.launch {
      try {
        val installer = spec.installerFactory(context)
        installSucceeded =
            withContext(Dispatchers.IO) {
              installer.install { line ->
                scope.launch(Dispatchers.Main) {
                  if (!isHostUiUnavailable()) {
                    appendEditorOutput(outputText, outputBuilder, line)
                  }
                }
              }
            }

        progressIndicator.visibility = View.GONE
        if (installSucceeded) {
          appendEditorOutput(outputText, outputBuilder, "\nInstallation completed successfully!")
          if (!isHostUiUnavailable()) {
            showSuccessfullyInstalledDialog(context, spec.displayName)
          }
        } else {
          appendEditorOutput(
              outputText,
              outputBuilder,
              "\nInstallation failed. Please check the output above.",
          )
          copyButton.visibility = View.VISIBLE
        }
        closeButton.visibility = View.VISIBLE
      } catch (e: Exception) {
        installSucceeded = false
        progressIndicator.visibility = View.GONE
        appendEditorOutput(outputText, outputBuilder, "\nError: ${e.message}")
        copyButton.visibility = View.VISIBLE
        closeButton.visibility = View.VISIBLE
        e.printStackTrace()
      }
    }
  }

  private fun appendEditorOutput(
      outputText: IDEEditor,
      outputBuilder: StringBuilder,
      line: String,
  ) {
    outputBuilder.append(line).append("\n")
    outputText.setText(outputBuilder.toString())
    val lineCount = outputText.lineCount
    if (lineCount > 0) {
      val lastLine = lineCount - 1
      val lastLineLength = outputText.text.getLine(lastLine).length
      outputText.setSelection(
          Range(
              Position(lastLine, lastLineLength, -1),
              Position(lastLine, lastLineLength, -1),
          )
      )
    }
  }

  private fun showSuccessfullyInstalledDialog(ctx: Context, displayName: String) {
    MaterialAlertDialogBuilder(ctx)
        .setTitle(ctx.getString(CoreStrings.lsp_installed_title))
        .setMessage("$displayName has been installed and is ready to use.")
        .setPositiveButton(ctx.getString(CoreStrings.lsp_ok_button), null)
        .show()
  }
}
