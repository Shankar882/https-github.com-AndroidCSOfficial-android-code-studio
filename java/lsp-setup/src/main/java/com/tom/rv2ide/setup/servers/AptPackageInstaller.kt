/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.setup.servers

import android.content.Context
import com.tom.rv2ide.shell.executeProcessAsync
import com.tom.rv2ide.utils.Environment
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Shared Termux APT package installer used for language toolchains (Clang, Python, Rust, etc.)
 * and external build tools (Autotools, CMake, Ninja, Make).
 */
open class AptPackageInstaller(
    protected val context: Context,
    private val packages: List<String>,
    private val requiredBinaries: List<String>,
    private val displayName: String,
) : ILanguageServerInstaller {

  private var hasOverwriteError = false
  private var hasUnmetDependencies = false

  override fun isInstalled(): Boolean {
    return requiredBinaries.all { File(Environment.BIN_DIR, it).exists() }
  }

  override fun install(onOutput: (String) -> Unit): Boolean {
    return try {
      val env = mutableMapOf<String, String>()
      Environment.putEnvironment(env, false)

      hasOverwriteError = false
      hasUnmetDependencies = false

      if (!checkPackagingBinaries(onOutput)) {
        onOutput("\nWarning: Packaging helpers missing from PATH, continuing anyway...")
      }

      onOutput("\nRunning dpkg --configure -a...")
      val dpkgExit = runAptTool("dpkg", listOf("--configure", "-a"), env, onOutput)
      onOutput("\ndpkg --configure -a completed (exit code: $dpkgExit)")

      if (dpkgExit != 0 && hasOverwriteError) {
        onOutput("\nDetected package conflict. Retrying with --force-overwrite...")
        runAptTool("dpkg", listOf("--force-overwrite", "--configure", "-a"), env, onOutput)
      }

      onOutput("\nUpdating package lists (apt --fix-missing update)...")
      runAptTool("apt", listOf("--fix-missing", "update"), env, onOutput)

      val packageListLabel = packages.joinToString(" ")
      onOutput("\nInstalling $displayName ($packageListLabel)...")
      hasOverwriteError = false
      hasUnmetDependencies = false

      val installExit = runAptTool("apt", listOf("install", "-y") + packages, env, onOutput)
      onOutput("\n$displayName installation exited with code $installExit")

      if (installExit == 0 && isInstalled()) {
        onOutput("\n$displayName installed successfully!")
        return true
      }

      if (hasOverwriteError || hasUnmetDependencies) {
        onOutput("\nDetected package conflicts. Retrying with --force-overwrite...")
        return installWithRecovery(env, onOutput)
      }

      onOutput("\nRunning apt --fix-broken install...")
      runAptTool("apt", listOf("--fix-broken", "install", "-y"), env, onOutput)
      if (isInstalled()) {
        onOutput("\n$displayName binaries found after recovery!")
        return true
      }

      onOutput("\n$displayName binaries not found after installation.")
      false
    } catch (e: Exception) {
      onOutput("\nError during installation: ${e.message}")
      false
    }
  }

  private fun installWithRecovery(
      env: Map<String, String>,
      onOutput: (String) -> Unit,
  ): Boolean {
    val forceOpts = listOf("-o", "Dpkg::Options::=--force-overwrite")
    runAptTool("apt", forceOpts + listOf("--fix-broken", "install", "-y"), env, onOutput)
    if (isInstalled()) {
      onOutput("\n$displayName binaries found after fix-broken!")
      return true
    }

    val retryExit =
        runAptTool("apt", forceOpts + listOf("install", "-y") + packages, env, onOutput)
    onOutput("\nForce installation completed (exit code: $retryExit)")
    if (isInstalled()) {
      onOutput("\n$displayName installed successfully!")
      return true
    }

    runAptTool("apt", forceOpts + listOf("install", "-f", "-y"), env, onOutput)
    return isInstalled()
  }

  private fun runAptTool(
      toolName: String,
      args: List<String>,
      env: Map<String, String>,
      onOutput: (String) -> Unit,
  ): Int {
    val process = executeProcessAsync {
      command = listOf(File(Environment.BIN_DIR, toolName).absolutePath) + args
      environment = env
      workingDirectory = Environment.HOME
      redirectErrorStream = true
    }
    readProcessOutput(process, onOutput)
    return process.waitFor()
  }

  private fun checkPackagingBinaries(onOutput: (String) -> Unit): Boolean {
    return try {
      onOutput("Checking system PATH...")
      val sbinDir = File(Environment.PREFIX, "sbin")
      if (!sbinDir.exists()) {
        sbinDir.mkdirs()
      }
      if (!File(Environment.BIN_DIR, "dpkg-deb").exists()) {
        onOutput("dpkg-deb not found in ${Environment.BIN_DIR.absolutePath}")
      }
      if (!File(Environment.BIN_DIR, "start-stop-daemon").exists()) {
        onOutput("start-stop-daemon not found in ${Environment.BIN_DIR.absolutePath}")
      }
      true
    } catch (e: Exception) {
      onOutput("Error checking PATH: ${e.message}")
      false
    }
  }

  private fun readProcessOutput(process: Process, onOutput: (String) -> Unit) {
    BufferedReader(InputStreamReader(process.inputStream)).useLines { lines ->
      var lineCount = 0
      lines.forEach { line ->
        onOutput(line)
        if (
            line.contains("trying to overwrite", ignoreCase = true) ||
                line.contains("which is also in package", ignoreCase = true)
        ) {
          hasOverwriteError = true
        }
        if (
            line.contains("Unmet dependencies", ignoreCase = true) ||
                line.contains("fix-broken install", ignoreCase = true)
        ) {
          hasUnmetDependencies = true
        }
        lineCount++
        if (lineCount % 5 == 0) {
          Thread.sleep(10)
        }
      }
    }
  }
}
