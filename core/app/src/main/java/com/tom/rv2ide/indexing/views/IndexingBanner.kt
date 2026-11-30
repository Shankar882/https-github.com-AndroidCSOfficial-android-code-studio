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

package com.tom.rv2ide.indexing.views

import android.animation.ObjectAnimator
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.DrawableRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import com.tom.rv2ide.R
import com.tom.rv2ide.databinding.LayoutIndexingBannerBinding

/*
 * Banner view to show indexing progress and custom notifications
 * @author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 */
class IndexingBanner private constructor(
  private val activity: Activity,
  private val initialTitle: String?,
  private val initialMessage: String?,
  @DrawableRes private val iconResId: Int?
) {

  private var binding: LayoutIndexingBannerBinding? = null
  private var isShowing = false
  private var onDismissListener: (() -> Unit)? = null
  private val mainHandler = Handler(Looper.getMainLooper())
  private val activeAnimators = mutableListOf<ObjectAnimator>()
  private var pendingHideRunnable: Runnable? = null

  // Backward compatibility: Constructor for existing usage
  constructor(activity: Activity) : this(activity, null, null, null)

  fun setOnDismissListener(listener: (() -> Unit)?) {
    onDismissListener = listener
  }

  /**
   * Show the indexing banner cleanly below the editor toolbar so toolbar actions stay clickable.
   * @param autoHideAfterMillis Optional duration in milliseconds after which banner will auto-hide. Pass null to disable auto-hide.
   */
  fun show(autoHideAfterMillis: Long? = null) {
    if (activity.isFinishing || activity.isDestroyed) return

    // Cancel any in-flight hide animation before deciding whether we are already visible
    cancelAnimations()
    if (isShowing && binding != null) {
      scheduleAutoHide(autoHideAfterMillis)
      return
    }

    val rootView = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
    removeFromParent(binding?.root)

    val newBinding = LayoutIndexingBannerBinding.inflate(LayoutInflater.from(activity)).apply {
      title = initialTitle ?: "Indexing project..."
      message = initialMessage ?: "Preparing..."

      this@IndexingBanner.iconResId?.let {
        iconImageView.setImageResource(it)
        iconImageView.visibility = View.VISIBLE
      } ?: run {
        iconImageView.visibility = View.GONE
      }

      // Allow dismissing immediately by tapping the banner
      bannerContainer.setOnClickListener {
        hide()
        onDismissListener?.invoke()
      }
    }
    binding = newBinding

    val sideMargin = dpToPx(16)
    val layoutParams = FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
      Gravity.TOP
    ).apply {
      marginStart = sideMargin
      marginEnd = sideMargin
      topMargin = computeSafeTopMargin(rootView)
    }
    rootView.addView(newBinding.root, layoutParams)

    isShowing = true

    val banner = newBinding.bannerContainer
    banner.scaleY = 0f
    banner.scaleX = 0.95f
    banner.alpha = 0f
    banner.translationY = -40f
    banner.pivotY = 0f

    banner.post {
      if (binding !== newBinding || !isShowing) return@post

      // Refresh top margin once layout bounds of editor_toolbar are guaranteed
      (newBinding.root.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
        val updatedTop = computeSafeTopMargin(rootView)
        if (lp.topMargin != updatedTop) {
          lp.topMargin = updatedTop
          newBinding.root.layoutParams = lp
        }
      }

      banner.pivotX = banner.width / 2f
      startAnimator(ObjectAnimator.ofFloat(banner, "scaleY", 0f, 1.05f, 1f).apply {
        duration = 250
        interpolator = android.view.animation.OvershootInterpolator(1.0f)
      })
      startAnimator(ObjectAnimator.ofFloat(banner, "scaleX", 0.95f, 1f).apply {
        duration = 200
        interpolator = android.view.animation.DecelerateInterpolator()
      })
      startAnimator(ObjectAnimator.ofFloat(banner, "translationY", -30f, 0f).apply {
        duration = 220
        interpolator = android.view.animation.DecelerateInterpolator()
      })
      startAnimator(ObjectAnimator.ofFloat(banner, "alpha", 0f, 1f).apply {
        duration = 180
        interpolator = android.view.animation.DecelerateInterpolator()
      })
    }

    scheduleAutoHide(autoHideAfterMillis)
  }

  /**
   * Update the subtitle text (progress message)
   */
  fun updateMessage(message: String) {
    binding?.message = message
  }

  /**
   * Update the title text
   */
  fun updateTitle(title: String) {
    binding?.title = title
  }

  /**
   * Update the icon
   */
  fun updateIcon(@DrawableRes iconResId: Int?) {
    binding?.iconImageView?.let { imageView ->
      if (iconResId != null && iconResId != 0) {
        imageView.setImageResource(iconResId)
        imageView.visibility = View.VISIBLE
      } else {
        imageView.visibility = View.GONE
      }
    }
  }

  /**
   * Hide the banner with slide-up animation
   */
  fun hide() {
    val activeBinding = binding ?: run {
      isShowing = false
      return
    }
    if (!isShowing) return

    isShowing = false
    cancelAnimations()

    val banner = activeBinding.bannerContainer
    val viewToRemove = activeBinding.root
    // Detach reference immediately so a fast subsequent show() cannot collide with removal
    binding = null

    banner.pivotY = 0f
    banner.pivotX = banner.width / 2f

    startAnimator(ObjectAnimator.ofFloat(banner, "scaleY", banner.scaleY, 0f).apply {
      duration = 180
      interpolator = android.view.animation.AccelerateInterpolator()
    })
    startAnimator(ObjectAnimator.ofFloat(banner, "scaleX", banner.scaleX, 0.95f).apply {
      duration = 180
      interpolator = android.view.animation.AccelerateInterpolator()
    })
    startAnimator(ObjectAnimator.ofFloat(banner, "translationY", banner.translationY, -40f).apply {
      duration = 180
      interpolator = android.view.animation.AccelerateInterpolator()
    })
    startAnimator(ObjectAnimator.ofFloat(banner, "alpha", banner.alpha, 0f).apply {
      duration = 180
      interpolator = android.view.animation.AccelerateInterpolator()
    })

    val hideTask = Runnable {
      removeFromParent(viewToRemove)
      pendingHideRunnable = null
    }
    pendingHideRunnable = hideTask
    mainHandler.postDelayed(hideTask, 190)
  }

  private fun computeSafeTopMargin(rootView: ViewGroup): Int {
    val statusBarHeight = ViewCompat.getRootWindowInsets(rootView)
      ?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
    val toolbar = activity.findViewById<View>(R.id.editor_toolbar)
    if (toolbar != null && toolbar.isShown && toolbar.height > 0) {
      val toolbarLoc = IntArray(2)
      val rootLoc = IntArray(2)
      toolbar.getLocationInWindow(toolbarLoc)
      rootView.getLocationInWindow(rootLoc)
      val belowToolbar = (toolbarLoc[1] - rootLoc[1]) + toolbar.height + dpToPx(8)
      if (belowToolbar > statusBarHeight) {
        return belowToolbar
      }
    }
    return statusBarHeight + dpToPx(8)
  }

  private fun scheduleAutoHide(autoHideAfterMillis: Long?) {
    autoHideAfterMillis ?: return
    val task = Runnable { hide() }
    pendingHideRunnable = task
    mainHandler.postDelayed(task, autoHideAfterMillis)
  }

  private fun startAnimator(animator: ObjectAnimator) {
    activeAnimators.add(animator)
    animator.start()
  }

  private fun cancelAnimations() {
    pendingHideRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingHideRunnable = null
    activeAnimators.forEach { it.cancel() }
    activeAnimators.clear()
  }

  private fun removeFromParent(view: View?) {
    (view?.parent as? ViewGroup)?.removeView(view)
  }

  private fun dpToPx(dp: Int): Int {
    return (dp * activity.resources.displayMetrics.density).toInt()
  }

  /**
   * Check if banner is currently showing
   */
  fun isShowing(): Boolean = isShowing

  /**
   * Builder class for creating custom banners
   */
  class Builder {
    private var activity: Activity? = null
    private var title: String? = null
    private var message: String? = null
    @DrawableRes private var iconResId: Int? = null
    private var autoHideAfterMillis: Long? = null

    /**
     * Set the activity (will be retrieved automatically if called from Activity)
     */
    fun activity(activity: Activity) = apply {
      this.activity = activity
    }

    /**
     * Set the activity from a Fragment
     */
    fun fragment(fragment: Fragment) = apply {
      this.activity = fragment.requireActivity()
    }

    /**
     * Set the banner title
     */
    fun title(title: String) = apply {
      this.title = title
    }

    /**
     * Set the banner message
     */
    fun message(message: String) = apply {
      this.message = message
    }

    /**
     * Set the banner icon (optional)
     */
    fun icon(@DrawableRes iconResId: Int?) = apply {
      this.iconResId = iconResId
    }

    /**
     * Set auto-hide duration in milliseconds (optional)
     * @param millis Duration after which banner will automatically hide. Pass null to disable.
     */
    fun autoHide(millis: Long?) = apply {
      this.autoHideAfterMillis = millis
    }

    /**
     * Build and return the IndexingBanner instance
     */
    fun build(): IndexingBanner {
      requireNotNull(activity) { "Activity must be set using activity() or fragment()" }
      return IndexingBanner(activity!!, title, message, iconResId)
    }

    /**
     * Build and show the banner immediately
     */
    fun show(): IndexingBanner {
      return build().apply { show(autoHideAfterMillis) }
    }
  }

  companion object {
    /**
     * Create a new builder for custom banners
     */
    @JvmStatic
    fun builder() = Builder()

    /**
     * Quick show method with all parameters
     * @param autoHideAfterMillis Optional duration in milliseconds after which banner will auto-hide
     */
    @JvmStatic
    fun show(
      activity: Activity,
      title: String,
      message: String,
      @DrawableRes iconResId: Int? = null,
      autoHideAfterMillis: Long? = null
    ): IndexingBanner {
      return builder()
        .activity(activity)
        .title(title)
        .message(message)
        .icon(iconResId)
        .autoHide(autoHideAfterMillis)
        .show()
    }

    /**
     * Quick show method from Fragment
     * @param autoHideAfterMillis Optional duration in milliseconds after which banner will auto-hide
     */
    @JvmStatic
    fun show(
      fragment: Fragment,
      title: String,
      message: String,
      @DrawableRes iconResId: Int? = null,
      autoHideAfterMillis: Long? = null
    ): IndexingBanner {
      return builder()
        .fragment(fragment)
        .title(title)
        .message(message)
        .icon(iconResId)
        .autoHide(autoHideAfterMillis)
        .show()
    }
  }
}