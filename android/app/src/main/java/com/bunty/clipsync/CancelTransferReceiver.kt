package com.bunty.clipsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class CancelTransferReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        
        when (action) {
            LocalSyncManager.ACTION_CHOICE_LATER -> {
                LocalSyncManager.selectPausedTransferOption(
                    context,
                    "later_on_wifi",
                    intent.getStringExtra(LocalSyncManager.EXTRA_TRANSFER_ID),
                    intent.getStringExtra(LocalSyncManager.EXTRA_TRANSFER_DIRECTION)
                )
            }
            LocalSyncManager.ACTION_CHOICE_CONTINUE -> {
                LocalSyncManager.selectPausedTransferOption(
                    context,
                    "continue_cloud",
                    intent.getStringExtra(LocalSyncManager.EXTRA_TRANSFER_ID),
                    intent.getStringExtra(LocalSyncManager.EXTRA_TRANSFER_DIRECTION)
                )
            }
            ACTION_CANCEL_RECEIVE -> {
                LocalSyncManager.cancelTransfer(
                    context,
                    intent.getStringExtra(LocalSyncManager.EXTRA_TRANSFER_ID),
                    direction = "receive"
                )
            }
            ACTION_CANCEL_SEND -> {
                val transferId = intent.getStringExtra(LocalSyncManager.EXTRA_TRANSFER_ID)
                val direction = intent.getStringExtra(LocalSyncManager.EXTRA_TRANSFER_DIRECTION)
                if (!transferId.isNullOrBlank()) {
                    LocalSyncManager.cancelTransfer(
                        context,
                        transferId,
                        notifyPeer = true,
                        direction = direction ?: "send"
                    )
                } else {
                    LocalSyncManager.cancelProcessing(context)
                }
            }
        }
    }

    companion object {
        const val ACTION_CANCEL_RECEIVE = "com.bunty.clipsync.ACTION_CANCEL_RECEIVE"
        const val ACTION_CANCEL_SEND = "com.bunty.clipsync.ACTION_CANCEL_SEND"
    }
}
