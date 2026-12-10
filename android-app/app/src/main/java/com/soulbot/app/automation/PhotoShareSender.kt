package com.soulbot.app.automation

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.soulbot.app.data.PhotoExchangePool
import com.soulbot.app.logging.RuntimeLog
import java.io.File

/**
 * 照片分享发送器（移植自商业版 platform.agent 的系统分享发送法）。
 *
 * 破解版做法不是无障碍点「+号→相册→选图」，而是：
 *   Android ACTION_SEND Intent → 指向 cn.soulapp.android 的 ShareChatTransitActivity
 *   → Soul 自己的分享界面弹出 → 用户/自动点联系人 → Soul 完成发送
 *
 * 优势：
 *   - 不依赖 Soul 内部控件结构（任何版本都能用）
 *   - 走系统级分享，Soul 认为就是用户手动分享
 *   - 图片类型不受 Soul 相册选择器限制
 *
 * 流程：
 *   1. 把照片通过 FileProvider 暴露成 content:// URI
 *   2. ACTION_SEND + EXTRA_STREAM 调起 ShareChatTransitActivity
 *   3. 等 Soul 分享界面出现，搜索目标联系人并点选
 *   4. Soul 自己发送
 */
object PhotoShareSender {

    const val SOUL_PACKAGE = "cn.soulapp.android"
    const val SHARE_ACTIVITY = "cn.soulapp.android.component.startup.share.ShareChatTransitActivity"

    /** 把池子里一张照片通过系统分享发给指定联系人 */
    fun sendToContact(
        ctx: Context,
        contactName: String,
        photo: PhotoExchangePool.PoolPhoto,
    ): Boolean {
        val uri = shareableUri(ctx, photo.file) ?: run {
            RuntimeLog.record(ctx, "photo share failed; reason=uri_unavailable; file=${photo.file.name}")
            return false
        }
        return launchShare(ctx, uri, contactName)
    }

    /** 从池子挑一张没给这个联系人发过的照片并分享 */
    fun sendFromPool(ctx: Context, contactName: String): Boolean {
        val pool = PhotoExchangePool.get(ctx)
        val photo = pool.nextPhotoFor(contactName) ?: run {
            RuntimeLog.record(ctx, "photo share failed; reason=pool_exhausted; contact=$contactName")
            return false
        }
        return sendToContact(ctx, contactName, photo).also { ok ->
            if (ok) pool.markSent(contactName, photo.id)
        }
    }

    /** 把文件转成 FileProvider content URI（Soul 需要可读的流） */
    private fun shareableUri(ctx: Context, file: File): Uri? {
        return runCatching {
            FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                file,
            )
        }.getOrNull()
    }

    private fun launchShare(ctx: Context, uri: Uri, contactName: String): Boolean {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            // 明确指向 Soul 的分享接收 Activity（不走系统选择器）
            setClassName(SOUL_PACKAGE, SHARE_ACTIVITY)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // 预填联系人名（Soul 分享页会搜索并选中）
            putExtra(Intent.EXTRA_TEXT, contactName)
        }
        return runCatching {
            ctx.startActivity(intent)
            RuntimeLog.record(ctx,
                "photo share launched; contact=$contactName; uri=${uri.lastPathSegment}")
            true
        }.getOrElse {
            RuntimeLog.record(ctx, "photo share launch failed; error=${it.message}")
            false
        }
    }
}
