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

package com.tom.rv2ide.utils

import android.content.Context
import android.os.Environment as AndroidEnvironment
import android.widget.EditText
import android.widget.LinearLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.models.FileItem
import java.io.File

/**
 * Shared directory listing, protected-path messaging, and Quick Jump navigation
 * helpers used by both [com.tom.rv2ide.fragments.FileBrowserFragment] and
 * [com.tom.rv2ide.fragments.FileBrowserDialogFragment].
 */
object FileBrowserNavigationHelper {

  sealed class DirectoryListing {
    data class Accessible(val items: List<FileItem>) : DirectoryListing()

    data object EmptyReadable : DirectoryListing()

    data class RestrictedWithoutRoot(val path: String, val message: String) : DirectoryListing()
  }

  data class QuickJumpDestination(val label: String, val path: String)

  fun defaultStartPath(): String {
    val ext = AndroidEnvironment.getExternalStorageDirectory()
    if (ext != null && ext.exists() && ext.canRead() && ext.listFiles() != null) {
      return ext.absolutePath
    }
    return Environment.HOME?.absolutePath ?: "/"
  }

  fun resolveInitialPath(candidate: String?, fallback: String): String {
    val trimmed = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
    val dir = File(trimmed)
    return if (dir.exists() && dir.isDirectory) dir.absolutePath else fallback
  }

  fun parentPath(path: String): String? {
    val normalized = normalizePath(path)
    if (normalized == "/") return null
    return File(normalized).parent ?: "/"
  }

  fun normalizePath(path: String): String {
    val expanded = Environment.expandHomePath(path)
    if (expanded.isEmpty()) return "/"
    return if (expanded.length > 1) expanded.trimEnd('/') else expanded
  }

  fun readDirectory(path: String): DirectoryListing {
    val normalized = normalizePath(path)
    val dir = File(normalized)
    if (!dir.exists() || !dir.isDirectory) {
      return DirectoryListing.RestrictedWithoutRoot(
          path = normalized,
          message = "This directory is unavailable or does not exist:\n$normalized",
      )
    }

    val children = dir.listFiles()
    if (children == null) {
      val homePath = Environment.HOME?.absolutePath ?: "/data/data/com.tom.rv2ide/files/home"
      val msg =
          if (isProtectedSystemPath(normalized)) {
            "Android blocks directory listing inside '$normalized' without root permissions.\n\n" +
                "You can still jump directly into your executable app private storage ($homePath) or enter a known subfolder path manually."
          } else {
            "Cannot list '$normalized' because read/storage permission is missing."
          }
      return DirectoryListing.RestrictedWithoutRoot(normalized, msg)
    }

    if (children.isEmpty()) {
      return DirectoryListing.EmptyReadable
    }

    val items =
        children
            .map { FileItem(it.name, it.path, it.isDirectory) }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
    return DirectoryListing.Accessible(items)
  }

  private fun isProtectedSystemPath(path: String): Boolean {
    return path == "/data" ||
        path.startsWith("/data/data") ||
        path.startsWith("/data/user") ||
        path.startsWith("/root") ||
        path.startsWith("/proc") ||
        path.startsWith("/sys")
  }

  fun quickJumpDestinations(projectPath: String?): List<QuickJumpDestination> {
    val list = mutableListOf<QuickJumpDestination>()
    if (!projectPath.isNullOrBlank() && File(projectPath).exists()) {
      list += QuickJumpDestination("Current Project (${File(projectPath).name})", projectPath)
    }
    Environment.HOME?.let { home ->
      list += QuickJumpDestination("App Home (\$HOME)", home.absolutePath)
    }
    Environment.PROJECTS_DIR?.let { projDir ->
      list += QuickJumpDestination("ACS Projects (Private)", projDir.absolutePath)
    }
    Environment.LEGACY_PROJECTS_DIR?.takeIf { it.exists() }?.let { legacyDir ->
      list += QuickJumpDestination("Shared Projects (Legacy)", legacyDir.absolutePath)
    }
    AndroidEnvironment.getExternalStorageDirectory()?.let { ext ->
      list += QuickJumpDestination("Internal Storage (/storage/emulated/0)", ext.absolutePath)
    }
    list += QuickJumpDestination("Filesystem Root (/)", "/")
    return list
  }

  fun showQuickJumpDialog(
      context: Context,
      currentPath: String,
      projectPath: String?,
      onNavigate: (String) -> Unit,
  ) {
    val destinations = quickJumpDestinations(projectPath)
    val labels = (destinations.map { it.label } + "Go to custom path...").toTypedArray()

    MaterialAlertDialogBuilder(context)
        .setTitle("Quick Jump")
        .setItems(labels) { _, index ->
          if (index == destinations.size) {
            showGoToPathDialog(context, currentPath, onNavigate)
          } else {
            onNavigate(destinations[index].path)
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  fun showGoToPathDialog(
      context: Context,
      currentPath: String,
      onNavigate: (String) -> Unit,
  ) {
    val density = context.resources.displayMetrics.density
    val padH = (20 * density).toInt()
    val padV = (8 * density).toInt()
    val container =
        LinearLayout(context).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(padH, padV, padH, 0)
        }
    val input =
        EditText(context).apply {
          setText(currentPath)
          setSingleLine(true)
          hint = Environment.HOME?.absolutePath ?: "/data/data/com.tom.rv2ide/files/home"
          setSelection(text.length)
        }
    container.addView(input)

    MaterialAlertDialogBuilder(context)
        .setTitle("Go to Path")
        .setMessage("Enter any directory path (including App Home under /data/data/...):")
        .setView(container)
        .setPositiveButton("Open") { _, _ ->
          val target = input.text?.toString()?.trim().orEmpty()
          if (target.isNotEmpty()) {
            onNavigate(normalizePath(target))
          }
        }
        .setNeutralButton("App Home") { _, _ ->
          Environment.HOME?.absolutePath?.let(onNavigate)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }
}
