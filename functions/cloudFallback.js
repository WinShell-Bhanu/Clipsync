const crypto = require("crypto");
const admin = require("firebase-admin");
const r2 = require("./r2Client");
const {
  HttpError,
  NONCE_COLLECTION,
  handleRegisterDevice,
  authenticateDeviceRequest,
} = require("./cloudAuth");

const TRANSFERS_COLLECTION = "cloudTransfers";
const QUOTA_COLLECTION = "cloudQuota";

// 1 GiB per pairing per UTC day
const DAILY_QUOTA_LIMIT_BYTES = 1073741824;
// CLSC1 constants
const CLSC1_FORMAT_VERSION = 1;
const CLSC1_CHUNK_SIZE_BYTES = 1048576; // 1 MiB plaintext
const CLSC1_CHUNK_OVERHEAD_BYTES = 20; // 4-byte length + 16-byte GCM tag
// 4 encrypted chunks = 4,194,384 bytes per pipelined segment (~4 MiB)
const CLSC1_CHUNKS_PER_SEGMENT = 4;
// 8 encrypted chunks = 8,388,768 bytes (legacy multipart part size)
const CLSC1_CHUNKS_PER_PART = 8;
const CLSC1_PART_SIZE_BYTES =
  CLSC1_CHUNKS_PER_PART * (CLSC1_CHUNK_SIZE_BYTES + CLSC1_CHUNK_OVERHEAD_BYTES);
const MAX_PART_URLS_PER_CALL = 50;

// Segment sizing. Pipelined segments are independent R2 objects uploaded with
// a single presigned PUT each, so the S3/R2 *multipart* limits (min 5 MiB per
// part except last, max 5 GiB per part, max 10,000 parts, R2 requires uniform
// part size) do not strictly bind them. Larger segments reduce HTTP/TLS round
// trips and improve throughput on WAN/cellular links.
const CLSC1_MAX_SEGMENTS = 10000;
const CLSC1_MEDIUM_FILE_CHUNKS = 8; // > 8 MiB plaintext -> 8 MiB segments
const CLSC1_MEDIUM_CHUNKS_PER_SEGMENT = 8;
const CLSC1_LARGE_FILE_CHUNKS = 32; // > 32 MiB plaintext -> 16 MiB segments
const CLSC1_LARGE_CHUNKS_PER_SEGMENT = 16;

/**
 * Picks a uniform chunks-per-segment for a transfer based on its size.
 * @param {number} totalChunks Total 1 MiB chunks to be uploaded.
 * @return {number} Chunks per segment.
 */
function pickChunksPerSegment(totalChunks) {
  let cps = CLSC1_CHUNKS_PER_SEGMENT;
  if (totalChunks > CLSC1_LARGE_FILE_CHUNKS) {
    cps = CLSC1_LARGE_CHUNKS_PER_SEGMENT;
  } else if (totalChunks > CLSC1_MEDIUM_FILE_CHUNKS) {
    cps = CLSC1_MEDIUM_CHUNKS_PER_SEGMENT;
  }
  while (Math.ceil(totalChunks / cps) > CLSC1_MAX_SEGMENTS) cps *= 2;
  return cps;
}
const TRANSFER_TTL_MS = 24 * 60 * 60 * 1000; // 24 hours
const STALE_UPLOAD_TTL_MS = 2 * 60 * 60 * 1000; // 2 hours
const RECORD_RETENTION_MS = 48 * 60 * 60 * 1000; // 48 hours

/**
 * Returns the current UTC date key ("YYYY-MM-DD") and next UTC midnight ISO.
 * @return {{dateKey: string, resetAtUtc: string}}
 */
function getUtcDayWindow() {
  const now = new Date();
  const y = now.getUTCFullYear();
  const m = String(now.getUTCMonth() + 1).padStart(2, "0");
  const d = String(now.getUTCDate()).padStart(2, "0");
  const dateKey = `${y}-${m}-${d}`;
  const nextMidnight = new Date(Date.UTC(y, now.getUTCMonth(),
      now.getUTCDate() + 1, 0, 0, 0));
  return {
    dateKey: dateKey,
    resetAtUtc: nextMidnight.toISOString(),
  };
}

/**
 * Validates and sanitizes a transferId.
 * @param {string} transferId Transfer identifier.
 * @return {string} Validated transferId.
 */
function requireValidTransferId(transferId) {
  if (typeof transferId !== "string") {
    throw new HttpError(400, "INVALID_TRANSFER_ID", "transferId is required.");
  }
  const trimmed = transferId.trim();
  if (
    trimmed.length < 4 ||
    trimmed.length > 128 ||
    !/^[A-Za-z0-9._-]+$/.test(trimmed)
  ) {
    throw new HttpError(
        400,
        "INVALID_TRANSFER_ID",
        "transferId contains invalid characters or length.",
    );
  }
  return trimmed;
}

/**
 * Validates a non-negative safe integer byte count.
 * @param {*} value Candidate value.
 * @param {string} fieldName Field label.
 * @param {boolean} allowZero Whether 0 is permitted.
 * @return {number} Validated integer.
 */
function requireByteCount(value, fieldName, allowZero) {
  const n = Number(value);
  const minVal = allowZero ? 0 : 1;
  if (!Number.isSafeInteger(n) || n < minVal) {
    throw new HttpError(
        400,
        "INVALID_BYTE_COUNT",
        `${fieldName} must be an integer >= ${minVal}.`,
    );
  }
  return n;
}

/**
 * Computes deterministic CLSC1 encrypted object size for a remaining payload.
 * @param {number} remainingBytes Remaining plaintext bytes (> 0).
 * @param {number} chunkSize Plaintext chunk size.
 * @return {{totalChunks: number, expectedEncryptedSize: number}}
 */
function computeClsc1Sizes(remainingBytes, chunkSize) {
  const totalChunks = Math.ceil(remainingBytes / chunkSize);
  const expectedEncryptedSize =
    remainingBytes + totalChunks * CLSC1_CHUNK_OVERHEAD_BYTES;
  return {
    totalChunks: totalChunks,
    expectedEncryptedSize: expectedEncryptedSize,
  };
}

/**
 * Sends a silent FCM wake-up push to a destination device.
 * Never transmits signed URLs, pairing secrets, or encryption keys.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {string} destinationDeviceId Target device ID.
 * @param {string} transferId Transfer identifier.
 * @param {string} action Event action string.
 * @return {Promise<void>}
 */
async function sendCloudWakeupPush(
    db,
    destinationDeviceId,
    transferId,
    action,
) {
  if (!destinationDeviceId) return;
  try {
    let token = null;
    const directDoc = await db
        .collection("fcmTokens")
        .doc(destinationDeviceId)
        .get();
    if (directDoc.exists && directDoc.data() && directDoc.data().token) {
      token = directDoc.data().token;
    } else {
      const q = await db
          .collection("fcmTokens")
          .where("deviceId", "==", destinationDeviceId)
          .limit(1)
          .get();
      if (!q.empty && q.docs[0].data() && q.docs[0].data().token) {
        token = q.docs[0].data().token;
      }
    }
    if (!token) return;

    await admin.messaging().send({
      token: token,
      data: {
        type: "cloud_transfer_update",
        transferId: transferId,
        action: action,
      },
      android: {
        priority: "high",
      },
      apns: {
        payload: {
          aps: {
            "content-available": 1,
          },
        },
      },
    });
  } catch (err) {
    console.warn(
        `FCM wake-up failed for device=${destinationDeviceId} action=${action}`,
        err && err.message ? err.message : err,
    );
  }
}

/**
 * Releases reserved quota if it has not yet been committed.
 * Must only be called AFTER R2 abort/delete has been confirmed.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {string} pairingId Pairing ID.
 * @param {string} quotaDate UTC date string.
 * @param {number} reservedBytes Reserved byte count to release.
 * @return {Promise<void>}
 */
async function releaseQuotaReservation(
    db,
    pairingId,
    quotaDate,
    reservedBytes,
) {
  if (!quotaDate || !reservedBytes || reservedBytes <= 0) return;
  const quotaRef = db
      .collection(QUOTA_COLLECTION)
      .doc(`${pairingId}_${quotaDate}`);

  await db.runTransaction(async (tx) => {
    const snap = await tx.get(quotaRef);
    if (!snap.exists) return;
    const data = snap.data() || {};
    const currentReserved = Number(data.bytesReserved || 0);
    const nextReserved = Math.max(0, currentReserved - reservedBytes);
    tx.update(quotaRef, {
      bytesReserved: nextReserved,
      updatedAt: admin.firestore.Timestamp.now(),
    });
  });
}

/**
 * Builds deterministic R2 object key for a 1-based pipelined segment.
 * @param {string} prefixKey Base object key prefix.
 * @param {number} segmentNumber 1-based segment index.
 * @return {string} Segment object key.
 */
function buildSegmentKey(prefixKey, segmentNumber) {
  const padded = String(segmentNumber).padStart(5, "0");
  return `${prefixKey}/seg_${padded}.clsc1`;
}

/**
 * Computes exact expected encrypted byte size for a 1-based CLSC1 segment.
 * @param {number} remainingBytes Total remaining plaintext bytes.
 * @param {number} segmentNumber 1-based segment index.
 * @param {number} totalSegments Total segment count.
 * @param {number} [chunksPerSegment] Chunks per segment (default 4).
 * @return {number} Exact encrypted byte length of the segment.
 */
function expectedSegmentEncryptedSize(
    remainingBytes,
    segmentNumber,
    totalSegments,
    chunksPerSegment,
) {
  const cps = Number(chunksPerSegment) || CLSC1_CHUNKS_PER_SEGMENT;
  const segPlaintextCap = cps * CLSC1_CHUNK_SIZE_BYTES;
  const startPlain = (segmentNumber - 1) * segPlaintextCap;
  const endPlain = segmentNumber === totalSegments ?
    remainingBytes : Math.min(remainingBytes, startPlain + segPlaintextCap);
  const segPlainBytes = Math.max(0, endPlain - startPlain);
  const segChunks = Math.ceil(segPlainBytes / CLSC1_CHUNK_SIZE_BYTES);
  return segPlainBytes + segChunks * CLSC1_CHUNK_OVERHEAD_BYTES;
}

/**
 * Ensures R2 artifacts (single object, multipart upload, or pipelined segments)
 * are removed.
 * @param {object} transferData Firestore cloudTransfer document data.
 * @return {Promise<void>}
 */
async function cleanupR2Artifacts(transferData) {
  if (!transferData || !transferData.r2ObjectKey) return;
  if (transferData.uploadMode === "segmented") {
    const total = Number(transferData.totalSegments || 0);
    if (total > 0) {
      const keys = [];
      for (let i = 1; i <= total; i++) {
        keys.push(buildSegmentKey(transferData.r2ObjectKey, i));
      }
      await r2.deleteObjects(keys);
    }
    return;
  }
  if (transferData.r2UploadId) {
    await r2.abortMultipartUpload(
        transferData.r2ObjectKey,
        transferData.r2UploadId,
    );
  }
  await r2.deleteObject(transferData.r2ObjectKey);
}

/**
 * Resolves sender and receiver device IDs from caller context and role.
 * @param {object} ctx Authenticated caller context.
 * @param {string} callerTransferRole "sender" or "receiver".
 * @return {{senderDeviceId: string, receiverDeviceId: string,
 *   direction: string}}
 */
function resolveTransferParticipants(ctx, callerTransferRole) {
  let senderDeviceId;
  let receiverDeviceId;
  let senderPlatform;

  if (callerTransferRole === "sender") {
    senderDeviceId = ctx.deviceId;
    receiverDeviceId = ctx.peerDeviceId;
    senderPlatform = ctx.role;
  } else if (callerTransferRole === "receiver") {
    senderDeviceId = ctx.peerDeviceId;
    receiverDeviceId = ctx.deviceId;
    senderPlatform = ctx.role === "mac" ? "android" : "mac";
  } else {
    throw new HttpError(
        400,
        "INVALID_ROLE",
        "callerRole must be 'sender' or 'receiver'.",
    );
  }

  const direction = senderPlatform === "mac" ?
    "mac_to_android" : "android_to_mac";
  return {
    senderDeviceId: senderDeviceId,
    receiverDeviceId: receiverDeviceId,
    direction: direction,
  };
}

/**
 * POST /v1/requestCloudContinue
 * Supports both receiver-initiated continuation (with durable receiver offset)
 * and sender-initiated continuation (either awaiting_offset for midway
 * disconnects or freshOfflineTransfer for brand-new offline shares).
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Result payload.
 */
async function handleRequestCloudContinue(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const callerRole = body.callerRole === "receiver" ? "receiver" : "sender";
  const totalFileSize = requireByteCount(
      body.totalFileSize,
      "totalFileSize",
      false,
  );
  const participants = resolveTransferParticipants(ctx, callerRole);
  const transferRef = db.collection(TRANSFERS_COLLECTION).doc(transferId);
  const now = admin.firestore.Timestamp.now();
  const expiresAt = admin.firestore.Timestamp.fromMillis(
      Date.now() + TRANSFER_TTL_MS,
  );

  if (callerRole === "receiver") {
    const acknowledgedOffset = requireByteCount(
        body.acknowledgedOffset,
        "acknowledgedOffset",
        true,
    );
    if (acknowledgedOffset > totalFileSize) {
      throw new HttpError(
          400,
          "INVALID_OFFSET",
          "acknowledgedOffset cannot exceed totalFileSize.",
      );
    }

    const encryptedReceiverMeta =
      typeof body.encryptedReceiverMeta === "string" ?
        body.encryptedReceiverMeta : null;
    const alreadyComplete = acknowledgedOffset === totalFileSize;

    const outcome = await db.runTransaction(async (tx) => {
      const snap = await tx.get(transferRef);
      if (snap.exists) {
        const existing = snap.data() || {};
        if (existing.pairingId !== ctx.pairingId) {
          throw new HttpError(
              403,
              "TRANSFER_OWNERSHIP_MISMATCH",
              "Transfer belongs to a different pairing.",
          );
        }
        if (existing.receiverDeviceId !== ctx.deviceId) {
          throw new HttpError(
              403,
              "ROLE_MISMATCH",
              "Only the receiver can confirm a receiver offset.",
          );
        }
        if (
          existing.state === "uploading" ||
          existing.state === "streaming" ||
          existing.state === "ready_for_download" ||
          existing.state === "completed"
        ) {
          return {
            state: existing.state,
            acknowledgedOffset: existing.acknowledgedOffset,
            remainingBytes: existing.remainingBytes,
            shouldNotifySender: false,
          };
        }
      }

      const remainingBytes = totalFileSize - acknowledgedOffset;
      const nextState = alreadyComplete ?
        "completed" : "requested_by_receiver";
      const docPayload = {
        transferId: transferId,
        pairingId: ctx.pairingId,
        senderDeviceId: participants.senderDeviceId,
        receiverDeviceId: participants.receiverDeviceId,
        direction: participants.direction,
        state: nextState,
        initiatedBy: snap.exists && snap.data().initiatedBy ?
          snap.data().initiatedBy : "receiver",
        totalFileSize: totalFileSize,
        acknowledgedOffset: acknowledgedOffset,
        offsetConfirmedByReceiver: true,
        offsetConfirmedAt: now,
        freshOfflineTransfer: false,
        remainingBytes: remainingBytes,
        receiverCheckpointMeta: {
          durableOffset: acknowledgedOffset,
          encryptedReceiverMeta: encryptedReceiverMeta,
          confirmedAt: now,
        },
        objectDeleted: alreadyComplete,
        errorCode: null,
        errorMessage: null,
        createdAt: snap.exists && snap.data().createdAt ?
          snap.data().createdAt : now,
        updatedAt: now,
        expiresAt: expiresAt,
      };
      tx.set(transferRef, docPayload, {merge: true});
      return {
        state: nextState,
        acknowledgedOffset: acknowledgedOffset,
        remainingBytes: remainingBytes,
        shouldNotifySender: true,
      };
    });

    if (outcome.shouldNotifySender) {
      const action = alreadyComplete ? "completed" : "upload_requested";
      await sendCloudWakeupPush(
          db,
          participants.senderDeviceId,
          transferId,
          action,
      );
    }

    return {
      transferId: transferId,
      state: outcome.state,
      acknowledgedOffset: outcome.acknowledgedOffset,
      remainingBytes: outcome.remainingBytes,
    };
  }

  // Sender-initiated continuation:
  // For midway disconnects, we MUST wait for receiver's durable offset
  // (state = "awaiting_offset"). Only brand-new offline shares that never
  // connected locally may set freshOfflineTransfer = true (offset = 0).
  const freshOfflineTransfer = body.freshOfflineTransfer === true;
  const senderState = freshOfflineTransfer ?
    "requested_by_receiver" : "awaiting_offset";

  const senderOutcome = await db.runTransaction(async (tx) => {
    const snap = await tx.get(transferRef);
    if (snap.exists) {
      const existing = snap.data() || {};
      if (existing.pairingId !== ctx.pairingId) {
        throw new HttpError(
            403,
            "TRANSFER_OWNERSHIP_MISMATCH",
            "Transfer belongs to a different pairing.",
        );
      }
      if (existing.senderDeviceId !== ctx.deviceId) {
        throw new HttpError(
            403,
            "ROLE_MISMATCH",
            "Only the sender can initiate sender continuation.",
        );
      }
      if (
        existing.offsetConfirmedByReceiver === true ||
        existing.state === "uploading" ||
        existing.state === "streaming" ||
        existing.state === "ready_for_download" ||
        existing.state === "completed"
      ) {
        return {
          state: existing.state,
          acknowledgedOffset: existing.acknowledgedOffset,
          offsetConfirmedByReceiver:
            existing.offsetConfirmedByReceiver === true,
          shouldNotifyReceiver: false,
        };
      }
    }

    const docPayload = {
      transferId: transferId,
      pairingId: ctx.pairingId,
      senderDeviceId: participants.senderDeviceId,
      receiverDeviceId: participants.receiverDeviceId,
      direction: participants.direction,
      state: senderState,
      initiatedBy: "sender",
      totalFileSize: totalFileSize,
      acknowledgedOffset: freshOfflineTransfer ? 0 : null,
      offsetConfirmedByReceiver: false,
      freshOfflineTransfer: freshOfflineTransfer,
      remainingBytes: freshOfflineTransfer ? totalFileSize : null,
      objectDeleted: false,
      errorCode: null,
      errorMessage: null,
      createdAt: snap.exists && snap.data().createdAt ?
        snap.data().createdAt : now,
      updatedAt: now,
      expiresAt: expiresAt,
    };
    tx.set(transferRef, docPayload, {merge: true});
    return {
      state: senderState,
      acknowledgedOffset: freshOfflineTransfer ? 0 : null,
      offsetConfirmedByReceiver: false,
      shouldNotifyReceiver: !freshOfflineTransfer,
    };
  });

  if (senderOutcome.shouldNotifyReceiver) {
    await sendCloudWakeupPush(
        db,
        participants.receiverDeviceId,
        transferId,
        "confirm_offset",
    );
  }

  return {
    transferId: transferId,
    state: senderOutcome.state,
    acknowledgedOffset: senderOutcome.acknowledgedOffset,
    offsetConfirmedByReceiver: senderOutcome.offsetConfirmedByReceiver,
  };
}

/**
 * POST /v1/confirmReceiverOffset
 * Receiver reports its exact fsynced durable offset for a transfer awaiting
 * offset confirmation.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Updated transfer status.
 */
async function handleConfirmReceiverOffset(db, ctx, body) {
  const payload = Object.assign({}, body, {callerRole: "receiver"});
  return handleRequestCloudContinue(db, ctx, payload);
}

/**
 * POST /v1/createCloudTransfer
 * Sender reserves daily quota and creates an R2 single or multipart upload.
 * Strictly requires receiver-confirmed offset unless freshOfflineTransfer.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Upload plan and initial presigned URL(s).
 */
async function handleCreateCloudTransfer(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const totalFileSize = requireByteCount(
      body.totalFileSize,
      "totalFileSize",
      false,
  );
  const requestedOffset = requireByteCount(
      body.acknowledgedOffset,
      "acknowledgedOffset",
      true,
  );
  const freshOfflineTransfer = body.freshOfflineTransfer === true;

  if (requestedOffset >= totalFileSize) {
    throw new HttpError(
        400,
        "NOTHING_REMAINING",
        "acknowledgedOffset must be strictly less than totalFileSize.",
    );
  }

  const encryption = body.encryption || {};
  if (
    encryption.formatVersion !== CLSC1_FORMAT_VERSION ||
    encryption.chunkSize !== CLSC1_CHUNK_SIZE_BYTES ||
    typeof encryption.saltBase64 !== "string" ||
    typeof encryption.encryptedMetaBlob !== "string" ||
    !encryption.encryptedMetaBlob.trim()
  ) {
    throw new HttpError(
        400,
        "INVALID_ENCRYPTION_META",
        "Valid CLSC1 encryption metadata is required.",
    );
  }

  const saltBuf = Buffer.from(encryption.saltBase64, "base64");
  if (saltBuf.length !== 16) {
    throw new HttpError(
        400,
        "INVALID_SALT",
        "CLSC1 saltBase64 must decode to exactly 16 bytes.",
    );
  }

  const remainingBytes = totalFileSize - requestedOffset;
  if (remainingBytes > DAILY_QUOTA_LIMIT_BYTES) {
    throw new HttpError(
        429,
        "QUOTA_EXCEEDED",
        "Remaining file size exceeds the 1 GiB daily cloud allowance.",
        {
          dailyLimit: DAILY_QUOTA_LIMIT_BYTES,
          requiredBytes: remainingBytes,
        },
    );
  }

  const sizes = computeClsc1Sizes(remainingBytes, CLSC1_CHUNK_SIZE_BYTES);
  const useSegmented = sizes.totalChunks > CLSC1_CHUNKS_PER_SEGMENT;
  const uploadMode = useSegmented ? "segmented" : "single";
  const chunksPerSegment = useSegmented ?
    pickChunksPerSegment(sizes.totalChunks) : CLSC1_CHUNKS_PER_SEGMENT;
  const totalSegments = useSegmented ?
    Math.ceil(sizes.totalChunks / chunksPerSegment) : 1;
  const segmentSizeBytes =
    chunksPerSegment * (CLSC1_CHUNK_SIZE_BYTES + CLSC1_CHUNK_OVERHEAD_BYTES);
  const totalParts = totalSegments;

  const attemptId = crypto.randomBytes(8).toString("hex");
  const safePairing = ctx.pairingId.replace(/[^A-Za-z0-9._-]/g, "_");
  const r2ObjectKey = useSegmented ?
    `transfers/${safePairing}/${transferId}/${attemptId}` :
    `transfers/${safePairing}/${transferId}/${attemptId}.clsc1`;
  const dayWindow = getUtcDayWindow();
  const participants = resolveTransferParticipants(ctx, "sender");

  const transferRef = db.collection(TRANSFERS_COLLECTION).doc(transferId);
  const quotaRef = db
      .collection(QUOTA_COLLECTION)
      .doc(`${ctx.pairingId}_${dayWindow.dateKey}`);

  const now = admin.firestore.Timestamp.now();
  const expiresAt = admin.firestore.Timestamp.fromMillis(
      Date.now() + TRANSFER_TTL_MS,
  );

  // Atomically validate offset ownership and reserve daily quota.
  const txResult = await db.runTransaction(async (tx) => {
    const transferSnap = await tx.get(transferRef);
    const quotaSnap = await tx.get(quotaRef);

    let previousR2ToClean = null;
    if (transferSnap.exists) {
      const existing = transferSnap.data() || {};
      if (existing.pairingId !== ctx.pairingId) {
        throw new HttpError(
            403,
            "TRANSFER_OWNERSHIP_MISMATCH",
            "Transfer belongs to a different pairing.",
        );
      }
      if (existing.senderDeviceId !== ctx.deviceId) {
        throw new HttpError(
            403,
            "ROLE_MISMATCH",
            "Only the transfer sender can create a cloud upload.",
        );
      }
      if (existing.state === "completed") {
        throw new HttpError(
            409,
            "ALREADY_COMPLETED",
            "Transfer is already completed.",
        );
      }
      if (existing.state === "cancelled") {
        throw new HttpError(
            409,
            "TRANSFER_CANCELLED",
            "Transfer has been cancelled.",
        );
      }

      // Enforce receiver-confirmed byte offset whenever one exists or is needed
      if (existing.offsetConfirmedByReceiver === true) {
        if (existing.acknowledgedOffset !== requestedOffset) {
          throw new HttpError(
              409,
              "OFFSET_MISMATCH",
              "Requested offset does not match receiver-confirmed offset.",
              {
                authoritativeOffset: existing.acknowledgedOffset,
              },
          );
        }
      } else if (!(freshOfflineTransfer && requestedOffset === 0)) {
        throw new HttpError(
            409,
            "OFFSET_NOT_CONFIRMED",
            "Receiver must confirm durable byte offset before cloud upload.",
        );
      }

      if (
        (existing.state === "uploading" || existing.state === "streaming") &&
        existing.r2ObjectKey &&
        existing.quotaReservedBytes > 0 &&
        !existing.quotaCommitted
      ) {
        // Idempotent retry of the exact same active upload attempt
        if (
          existing.acknowledgedOffset === requestedOffset &&
          existing.remainingBytes === remainingBytes &&
          existing.encryption &&
          existing.encryption.saltBase64 === encryption.saltBase64
        ) {
          return {
            reusedExisting: true,
            transferData: existing,
          };
        }
        previousR2ToClean = {
          uploadMode: existing.uploadMode || "single",
          totalSegments: existing.totalSegments || 0,
          r2ObjectKey: existing.r2ObjectKey,
          r2UploadId: existing.r2UploadId || null,
          quotaDate: existing.quotaDate || null,
          quotaReservedBytes: existing.quotaReservedBytes || 0,
        };
      }
    } else if (!(freshOfflineTransfer && requestedOffset === 0)) {
      throw new HttpError(
          409,
          "OFFSET_NOT_CONFIRMED",
          "Receiver must confirm durable byte offset before cloud upload.",
      );
    }

    const quotaData = quotaSnap.exists ? quotaSnap.data() : {};
    const bytesUsed = Number(quotaData.bytesUsed || 0);
    const bytesReserved = Number(quotaData.bytesReserved || 0);
    const usedAndReserved = bytesUsed + bytesReserved;

    if (usedAndReserved + remainingBytes > DAILY_QUOTA_LIMIT_BYTES) {
      const available = Math.max(0, DAILY_QUOTA_LIMIT_BYTES - usedAndReserved);
      throw new HttpError(
          429,
          "QUOTA_EXCEEDED",
          "Daily 1 GiB cloud allowance exceeded for this pairing.",
          {
            dailyLimit: DAILY_QUOTA_LIMIT_BYTES,
            bytesUsed: bytesUsed,
            bytesReserved: bytesReserved,
            remainingAllowance: available,
            requiredBytes: remainingBytes,
            resetAtUtc: dayWindow.resetAtUtc,
          },
      );
    }

    tx.set(quotaRef, {
      pairingId: ctx.pairingId,
      date: dayWindow.dateKey,
      dailyLimit: DAILY_QUOTA_LIMIT_BYTES,
      bytesUsed: bytesUsed,
      bytesReserved: bytesReserved + remainingBytes,
      updatedAt: now,
    }, {merge: true});

    const newTransferDoc = {
      transferId: transferId,
      pairingId: ctx.pairingId,
      senderDeviceId: participants.senderDeviceId,
      receiverDeviceId: participants.receiverDeviceId,
      direction: participants.direction,
      state: "uploading",
      initiatedBy: transferSnap.exists && transferSnap.data().initiatedBy ?
        transferSnap.data().initiatedBy : "sender",
      totalFileSize: totalFileSize,
      acknowledgedOffset: requestedOffset,
      offsetConfirmedByReceiver: transferSnap.exists ?
        transferSnap.data().offsetConfirmedByReceiver === true : false,
      freshOfflineTransfer: freshOfflineTransfer && requestedOffset === 0,
      remainingBytes: remainingBytes,
      expectedEncryptedSize: sizes.expectedEncryptedSize,
      uploadMode: uploadMode,
      r2ObjectKey: r2ObjectKey,
      r2UploadId: null,
      partSizeBytes: useSegmented ?
        segmentSizeBytes : CLSC1_PART_SIZE_BYTES,
      totalParts: totalParts,
      totalSegments: totalSegments,
      chunksPerSegment: chunksPerSegment,
      uploadedSegments: 0,
      uploadedSegmentSet: {},
      quotaDate: dayWindow.dateKey,
      quotaReservedBytes: remainingBytes,
      quotaCommitted: false,
      encryption: {
        formatVersion: CLSC1_FORMAT_VERSION,
        kdf: "HKDF-SHA256",
        cipher: "AES-256-GCM",
        saltBase64: encryption.saltBase64,
        chunkSize: CLSC1_CHUNK_SIZE_BYTES,
        baseOffset: requestedOffset,
        remainingBytes: remainingBytes,
        totalChunks: sizes.totalChunks,
        encryptedMetaBlob: encryption.encryptedMetaBlob,
      },
      objectDeleted: false,
      errorCode: null,
      errorMessage: null,
      createdAt: transferSnap.exists && transferSnap.data().createdAt ?
        transferSnap.data().createdAt : now,
      updatedAt: now,
      expiresAt: expiresAt,
    };

    tx.set(transferRef, newTransferDoc, {merge: true});
    return {
      reusedExisting: false,
      transferData: newTransferDoc,
      previousR2ToClean: previousR2ToClean,
    };
  });

  if (txResult.previousR2ToClean) {
    try {
      await cleanupR2Artifacts(txResult.previousR2ToClean);
      await releaseQuotaReservation(
          db,
          ctx.pairingId,
          txResult.previousR2ToClean.quotaDate,
          txResult.previousR2ToClean.quotaReservedBytes,
      );
    } catch (cleanErr) {
      console.warn("Failed cleaning superseded attempt:", cleanErr);
    }
  }

  const transfer = txResult.transferData;
  if (transfer.uploadMode === "single") {
    const putGrant = await r2.createSinglePutUrl(
        transfer.r2ObjectKey,
        transfer.expectedEncryptedSize,
    );
    return {
      transferId: transferId,
      uploadMode: "single",
      acknowledgedOffset: transfer.acknowledgedOffset,
      remainingBytes: transfer.remainingBytes,
      expectedEncryptedSize: transfer.expectedEncryptedSize,
      totalParts: 1,
      totalSegments: 1,
      chunksPerSegment: Number(
          transfer.chunksPerSegment || CLSC1_CHUNKS_PER_SEGMENT,
      ),
      partSizeBytes: transfer.partSizeBytes,
      uploadUrl: putGrant.url,
      expiresInSeconds: putGrant.expiresInSeconds,
    };
  }

  if (transfer.uploadMode === "segmented") {
    const segTotal = Number(transfer.totalSegments || 1);
    const txnChunksPerSegment = Number(
        transfer.chunksPerSegment || CLSC1_CHUNKS_PER_SEGMENT,
    );
    const initialCount = Math.min(segTotal, MAX_PART_URLS_PER_CALL);
    const segItems = [];
    for (let i = 1; i <= initialCount; i++) {
      segItems.push({
        segmentNumber: i,
        objectKey: buildSegmentKey(transfer.r2ObjectKey, i),
        contentLength: expectedSegmentEncryptedSize(
            Number(transfer.remainingBytes),
            i,
            segTotal,
            txnChunksPerSegment,
        ),
      });
    }
    const segUrls = await r2.createSegmentPutUrls(segItems);
    return {
      transferId: transferId,
      uploadMode: "segmented",
      acknowledgedOffset: transfer.acknowledgedOffset,
      remainingBytes: transfer.remainingBytes,
      expectedEncryptedSize: transfer.expectedEncryptedSize,
      totalParts: segTotal,
      totalSegments: segTotal,
      chunksPerSegment: txnChunksPerSegment,
      partSizeBytes: txnChunksPerSegment *
        (CLSC1_CHUNK_SIZE_BYTES + CLSC1_CHUNK_OVERHEAD_BYTES),
      partUrls: segUrls.map((s) => ({
        partNumber: s.segmentNumber,
        url: s.url,
        expiresInSeconds: s.expiresInSeconds,
      })),
    };
  }

  // Multipart upload setup
  let uploadId = transfer.r2UploadId;
  if (!uploadId) {
    try {
      uploadId = await r2.createMultipartUpload(transfer.r2ObjectKey);
      await transferRef.update({
        r2UploadId: uploadId,
        updatedAt: admin.firestore.Timestamp.now(),
      });
    } catch (err) {
      // Roll back quota reservation if R2 multipart creation failed.
      await releaseQuotaReservation(
          db,
          ctx.pairingId,
          transfer.quotaDate,
          transfer.quotaReservedBytes,
      );
      await transferRef.update({
        state: "failed",
        quotaReservedBytes: 0,
        errorCode: "R2_MULTIPART_INIT_FAILED",
        errorMessage: "Failed to initialize R2 multipart upload.",
        updatedAt: admin.firestore.Timestamp.now(),
      });
      throw new HttpError(
          502,
          "R2_MULTIPART_INIT_FAILED",
          "Failed to initialize cloud upload.",
      );
    }
  }

  const initialCount = Math.min(transfer.totalParts, MAX_PART_URLS_PER_CALL);
  const initialPartNumbers = [];
  for (let i = 1; i <= initialCount; i++) {
    initialPartNumbers.push(i);
  }
  const partUrls = await r2.createUploadPartUrls(
      transfer.r2ObjectKey,
      uploadId,
      initialPartNumbers,
  );

  return {
    transferId: transferId,
    uploadMode: "multipart",
    acknowledgedOffset: transfer.acknowledgedOffset,
    remainingBytes: transfer.remainingBytes,
    expectedEncryptedSize: transfer.expectedEncryptedSize,
    totalParts: transfer.totalParts,
    partSizeBytes: transfer.partSizeBytes,
    partUrls: partUrls,
  };
}

/**
 * Loads cloudTransfers/{transferId} and verifies pairing ownership.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {string} transferId Transfer ID.
 * @param {string} pairingId Authenticated pairing ID.
 * @return {Promise<{ref: FirebaseFirestore.DocumentReference, data: object}>}
 */
async function loadOwnedTransfer(db, transferId, pairingId) {
  const ref = db.collection(TRANSFERS_COLLECTION).doc(transferId);
  const snap = await ref.get();
  if (!snap.exists) {
    throw new HttpError(404, "TRANSFER_NOT_FOUND", "Cloud transfer not found.");
  }
  const data = snap.data() || {};
  if (data.pairingId !== pairingId) {
    throw new HttpError(
        403,
        "TRANSFER_OWNERSHIP_MISMATCH",
        "Transfer does not belong to this pairing.",
    );
  }
  return {ref: ref, data: data};
}

/**
 * POST /v1/getUploadUrl
 * Issues a fresh presigned PUT URL for a single-part upload in progress.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Presigned upload URL.
 */
async function handleGetUploadUrl(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  if (data.senderDeviceId !== ctx.deviceId) {
    throw new HttpError(403, "ROLE_MISMATCH", "Only sender may upload.");
  }
  if (data.state !== "uploading" || data.uploadMode !== "single") {
    throw new HttpError(
        409,
        "INVALID_TRANSFER_STATE",
        "Transfer is not accepting single-part uploads.",
    );
  }

  const grant = await r2.createSinglePutUrl(
      data.r2ObjectKey,
      data.expectedEncryptedSize,
  );
  return {
    transferId: transferId,
    uploadUrl: grant.url,
    expiresInSeconds: grant.expiresInSeconds,
    expectedEncryptedSize: data.expectedEncryptedSize,
  };
}

/**
 * POST /v1/getUploadPartUrls
 * Issues fresh presigned UploadPart URLs for requested part numbers.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Presigned part URLs.
 */
async function handleGetUploadPartUrls(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  if (data.senderDeviceId !== ctx.deviceId) {
    throw new HttpError(403, "ROLE_MISMATCH", "Only sender may upload parts.");
  }
  if (
    data.state !== "uploading" ||
    data.uploadMode !== "multipart" ||
    !data.r2UploadId
  ) {
    throw new HttpError(
        409,
        "INVALID_TRANSFER_STATE",
        "Transfer is not an active multipart upload.",
    );
  }

  const rawParts = Array.isArray(body.partNumbers) ? body.partNumbers : [];
  if (rawParts.length === 0 || rawParts.length > MAX_PART_URLS_PER_CALL) {
    throw new HttpError(
        400,
        "INVALID_PART_NUMBERS",
        `Provide 1 to ${MAX_PART_URLS_PER_CALL} partNumbers.`,
    );
  }

  const seen = {};
  const partNumbers = [];
  for (let i = 0; i < rawParts.length; i++) {
    const pn = Number(rawParts[i]);
    if (
      !Number.isSafeInteger(pn) ||
      pn < 1 ||
      pn > Number(data.totalParts || 1)
    ) {
      throw new HttpError(
          400,
          "INVALID_PART_NUMBER",
          `Part number out of range: ${rawParts[i]}`,
      );
    }
    if (!seen[pn]) {
      seen[pn] = true;
      partNumbers.push(pn);
    }
  }

  const partUrls = await r2.createUploadPartUrls(
      data.r2ObjectKey,
      data.r2UploadId,
      partNumbers,
  );
  return {
    transferId: transferId,
    partUrls: partUrls,
  };
}

/**
 * POST /v1/getSegmentUploadUrls
 * Issues fresh presigned PUT URLs for pipelined 4 MiB segment uploads.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Presigned segment PUT URLs.
 */
async function handleGetSegmentUploadUrls(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  if (data.senderDeviceId !== ctx.deviceId) {
    throw new HttpError(403, "ROLE_MISMATCH", "Only sender may upload.");
  }
  if (
    (data.state !== "uploading" && data.state !== "streaming") ||
    data.uploadMode !== "segmented"
  ) {
    throw new HttpError(
        409,
        "INVALID_TRANSFER_STATE",
        "Transfer is not an active segmented upload.",
    );
  }

  const rawNums = Array.isArray(body.segmentNumbers) ?
    body.segmentNumbers :
    (Array.isArray(body.partNumbers) ? body.partNumbers : []);
  if (rawNums.length === 0 || rawNums.length > MAX_PART_URLS_PER_CALL) {
    throw new HttpError(
        400,
        "INVALID_SEGMENT_NUMBERS",
        `Provide 1 to ${MAX_PART_URLS_PER_CALL} segmentNumbers.`,
    );
  }

  const totalSegs = Number(data.totalSegments || 1);
  const uploadedSegSet = data.uploadedSegmentSet || {};
  const seen = {};
  const items = [];
  for (let i = 0; i < rawNums.length; i++) {
    const sn = Number(rawNums[i]);
    if (!Number.isSafeInteger(sn) || sn < 1 || sn > totalSegs) {
      throw new HttpError(
          400,
          "INVALID_SEGMENT_NUMBER",
          `Segment number out of range: ${rawNums[i]}`,
      );
    }
    if (uploadedSegSet[String(sn)]) {
      throw new HttpError(
          409,
          "SEGMENT_ALREADY_UPLOADED",
          `Segment ${sn} has already been marked uploaded.`,
      );
    }
    if (!seen[sn]) {
      seen[sn] = true;
      items.push({
        segmentNumber: sn,
        objectKey: buildSegmentKey(data.r2ObjectKey, sn),
        contentLength: expectedSegmentEncryptedSize(
            Number(data.remainingBytes),
            sn,
            totalSegs,
            data.chunksPerSegment,
        ),
      });
    }
  }

  const segUrls = await r2.createSegmentPutUrls(items);
  return {
    transferId: transferId,
    partUrls: segUrls.map((s) => ({
      partNumber: s.segmentNumber,
      url: s.url,
      expiresInSeconds: s.expiresInSeconds,
    })),
  };
}

/**
 * POST /v1/markSegmentUploaded
 * Verifies a 4 MiB segment landed in R2 with exact CLSC1 length, advances the
 * contiguous `uploadedSegments` watermark so the receiver begins downloading
 * immediately in parallel, and wakes the receiver when segment 1 lands.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Updated segment upload watermark.
 */
async function handleMarkSegmentUploaded(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  if (data.senderDeviceId !== ctx.deviceId) {
    throw new HttpError(403, "ROLE_MISMATCH", "Only sender may mark segments.");
  }
  if (data.state === "ready_for_download" || data.state === "completed") {
    return {
      transferId: transferId,
      state: data.state,
      uploadedSegments: Number(data.totalSegments || 1),
      totalSegments: Number(data.totalSegments || 1),
    };
  }
  if (
    (data.state !== "uploading" && data.state !== "streaming") ||
    data.uploadMode !== "segmented"
  ) {
    throw new HttpError(
        409,
        "INVALID_TRANSFER_STATE",
        `Cannot mark segment in state '${data.state}'.`,
    );
  }

  const totalSegs = Number(data.totalSegments || 1);
  const segNum = Number(body.segmentNumber);
  if (!Number.isSafeInteger(segNum) || segNum < 1 || segNum > totalSegs) {
    throw new HttpError(400, "INVALID_SEGMENT_NUMBER", "Invalid segmentNumber");
  }

  const segKey = buildSegmentKey(data.r2ObjectKey, segNum);
  const expectedLen = expectedSegmentEncryptedSize(
      Number(data.remainingBytes),
      segNum,
      totalSegs,
      data.chunksPerSegment,
  );
  const head = await r2.headObject(segKey);
  if (!head.exists) {
    throw new HttpError(400, "SEGMENT_MISSING", "Segment not found in R2.");
  }
  if (head.contentLength !== expectedLen) {
    await r2.deleteObject(segKey);
    throw new HttpError(
        400,
        "SEGMENT_SIZE_MISMATCH",
        "Uploaded segment size mismatch.",
        {expected: expectedLen, actual: head.contentLength},
    );
  }

  const now = admin.firestore.Timestamp.now();
  const txOutcome = await db.runTransaction(async (tx) => {
    const snap = await tx.get(loaded.ref);
    const cur = snap.data() || {};
    if (cur.state !== "uploading" && cur.state !== "streaming") {
      return {
        state: cur.state,
        uploadedSegments: Number(cur.uploadedSegments || 0),
        shouldWakeReceiver: false,
      };
    }

    const segMap = Object.assign({}, cur.uploadedSegmentSet || {});
    segMap[String(segNum)] = true;
    let contiguous = Number(cur.uploadedSegments || 0);
    while (contiguous < totalSegs && segMap[String(contiguous + 1)]) {
      contiguous += 1;
    }

    const wasNotStreaming = false;
    const nextState = cur.state;

    tx.update(loaded.ref, {
      state: nextState,
      uploadedSegments: contiguous,
      uploadedSegmentSet: segMap,
      updatedAt: now,
    });

    return {
      state: nextState,
      uploadedSegments: contiguous,
      shouldWakeReceiver: wasNotStreaming,
    };
  });

  if (txOutcome.shouldWakeReceiver && data.receiverDeviceId) {
    await sendCloudWakeupPush(
        db,
        data.receiverDeviceId,
        transferId,
        "ready_for_download",
    );
  }

  return {
    transferId: transferId,
    state: txOutcome.state,
    uploadedSegments: txOutcome.uploadedSegments,
    totalSegments: totalSegs,
  };
}

/**
 * POST /v1/getSegmentDownloadUrls
 * Receiver requests presigned GET URLs for already-uploaded segments
 * (1..uploadedSegments) while the sender continues uploading later segments.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Segment download URLs and CLSC1 metadata.
 */
async function handleGetSegmentDownloadUrls(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  const isAuthorizedReceiver = data.receiverDeviceId ?
    data.receiverDeviceId === ctx.deviceId :
    data.senderDeviceId !== ctx.deviceId;
  if (!isAuthorizedReceiver) {
    throw new HttpError(
        403,
        "ROLE_MISMATCH",
        "Only the transfer receiver may download segments.",
    );
  }
  if (
    data.uploadMode !== "segmented" ||
    data.state !== "ready_for_download" ||
    data.objectDeleted
  ) {
    throw new HttpError(
        409,
        "NOT_READY_FOR_DOWNLOAD",
        `Transfer is not ready for segmented download (state=${data.state}).`,
    );
  }

  const totalSegs = Number(data.totalSegments || 1);
  const uploadedSegs = data.state === "ready_for_download" ?
    totalSegs : Number(data.uploadedSegments || 0);
  if (uploadedSegs < 1) {
    throw new HttpError(
        409,
        "NO_SEGMENTS_READY",
        "No segments have finished uploading yet.",
    );
  }

  const rawNums = Array.isArray(body.segmentNumbers) ? body.segmentNumbers : [];
  if (rawNums.length === 0 || rawNums.length > MAX_PART_URLS_PER_CALL) {
    throw new HttpError(
        400,
        "INVALID_SEGMENT_NUMBERS",
        `Provide 1 to ${MAX_PART_URLS_PER_CALL} segmentNumbers.`,
    );
  }

  const seen = {};
  const items = [];
  for (let i = 0; i < rawNums.length; i++) {
    const sn = Number(rawNums[i]);
    if (!Number.isSafeInteger(sn) || sn < 1 || sn > uploadedSegs) {
      throw new HttpError(
          409,
          "SEGMENT_NOT_UPLOADED",
          `Segment ${rawNums[i]} is not uploaded yet (ready=${uploadedSegs}).`,
      );
    }
    if (!seen[sn]) {
      seen[sn] = true;
      items.push({
        segmentNumber: sn,
        objectKey: buildSegmentKey(data.r2ObjectKey, sn),
      });
    }
  }

  const segUrls = await r2.createSegmentGetUrls(items);
  return {
    transferId: transferId,
    state: data.state,
    totalSegments: totalSegs,
    uploadedSegments: uploadedSegs,
    chunksPerSegment: Number(
        data.chunksPerSegment || CLSC1_CHUNKS_PER_SEGMENT,
    ),
    totalFileSize: data.totalFileSize,
    acknowledgedOffset: data.acknowledgedOffset,
    remainingBytes: data.remainingBytes,
    expectedEncryptedSize: data.expectedEncryptedSize,
    encryption: data.encryption,
    segmentUrls: segUrls.map((s) => ({
      segmentNumber: s.segmentNumber,
      url: s.url,
      expiresInSeconds: s.expiresInSeconds,
      expectedSize: expectedSegmentEncryptedSize(
          Number(data.remainingBytes),
          s.segmentNumber,
          totalSegs,
          data.chunksPerSegment,
      ),
    })),
  };
}

/**
 * POST /v1/completeCloudUpload
 * Finalizes single, multipart, or segmented upload, verifies R2 objects match
 * expected CLSC1 length, commits daily quota, and notifies receiver via FCM.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Finalized transfer state.
 */
async function handleCompleteCloudUpload(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  if (data.senderDeviceId !== ctx.deviceId) {
    throw new HttpError(
        403,
        "ROLE_MISMATCH",
        "Only sender may complete upload.",
    );
  }
  if (data.state === "ready_for_download" || data.state === "completed") {
    return {
      transferId: transferId,
      state: data.state,
      expectedEncryptedSize: data.expectedEncryptedSize,
    };
  }
  if (data.state !== "uploading" && data.state !== "streaming") {
    throw new HttpError(
        409,
        "INVALID_TRANSFER_STATE",
        `Cannot complete upload from state '${data.state}'.`,
    );
  }

  let finalETag = "";
  if (data.uploadMode === "segmented") {
    const totalSegs = Number(data.totalSegments || 1);
    // Verify ALL segments (1..totalSegs) in a single paginated ListObjectsV2
    // call (avoiding N sequential HeadObject RTTs) before committing quota or
    // notifying the receiver.
    const prefix = `${data.r2ObjectKey}/`;
    const objectSizes = await r2.listObjectsByPrefix(prefix);
    for (let sn = 1; sn <= totalSegs; sn++) {
      const segKey = buildSegmentKey(data.r2ObjectKey, sn);
      const expLen = expectedSegmentEncryptedSize(
          Number(data.remainingBytes),
          sn,
          totalSegs,
          data.chunksPerSegment,
      );
      const actualLen = objectSizes.get(segKey);
      if (actualLen === undefined || actualLen !== expLen) {
        throw new HttpError(
            400,
            "INCOMPLETE_SEGMENTS",
            `Segment ${sn} of ${totalSegs} is missing or size mismatched.`,
        );
      }
    }
  } else {
    if (data.uploadMode === "multipart") {
      const rawParts = Array.isArray(body.parts) ? body.parts : [];
      if (rawParts.length !== Number(data.totalParts)) {
        throw new HttpError(
            400,
            "INCOMPLETE_PARTS",
            `Expected ${data.totalParts} parts, received ${rawParts.length}.`,
        );
      }
      const normalized = rawParts
          .map((p) => ({
            partNumber: Number(p && p.partNumber),
            eTag: typeof (p && p.eTag) === "string" ? p.eTag.trim() : "",
          }))
          .sort((a, b) => a.partNumber - b.partNumber);

      for (let i = 0; i < normalized.length; i++) {
        if (normalized[i].partNumber !== i + 1 || !normalized[i].eTag) {
          throw new HttpError(
              400,
              "INVALID_PART_LIST",
              "Parts must cover 1..totalParts with valid ETags.",
          );
        }
      }

      await r2.completeMultipartUpload(
          data.r2ObjectKey,
          data.r2UploadId,
          normalized,
      );
    }

    // Verify the resulting R2 object exists and matches exact expected size.
    const head = await r2.headObject(data.r2ObjectKey);
    if (!head.exists) {
      throw new HttpError(
          400,
          "OBJECT_MISSING",
          "Uploaded object was not found in R2.",
      );
    }
    if (head.contentLength !== Number(data.expectedEncryptedSize)) {
      await r2.deleteObject(data.r2ObjectKey);
      throw new HttpError(
          400,
          "OBJECT_SIZE_MISMATCH",
          "Uploaded encrypted object size does not match expected CLSC1 size.",
          {
            expected: data.expectedEncryptedSize,
            actual: head.contentLength,
          },
      );
    }
    finalETag = head.eTag || "";
  }

  const quotaRef = db
      .collection(QUOTA_COLLECTION)
      .doc(`${ctx.pairingId}_${data.quotaDate}`);
  const now = admin.firestore.Timestamp.now();

  await db.runTransaction(async (tx) => {
    const tSnap = await tx.get(loaded.ref);
    const tData = tSnap.data() || {};
    if (tData.state !== "uploading" && tData.state !== "streaming") {
      return;
    }
    const reserved = Number(tData.quotaReservedBytes || 0);

    if (!tData.quotaCommitted && reserved > 0) {
      const qSnap = await tx.get(quotaRef);
      const qData = qSnap.exists ? qSnap.data() : {};
      const nextReserved = Math.max(
          0,
          Number(qData.bytesReserved || 0) - reserved,
      );
      const nextUsed = Number(qData.bytesUsed || 0) + reserved;
      tx.set(quotaRef, {
        pairingId: ctx.pairingId,
        date: tData.quotaDate,
        dailyLimit: DAILY_QUOTA_LIMIT_BYTES,
        bytesUsed: nextUsed,
        bytesReserved: nextReserved,
        updatedAt: now,
      }, {merge: true});
    }

    const updateFields = {
      state: "ready_for_download",
      r2UploadId: null,
      r2ETag: finalETag,
      quotaCommitted: true,
      uploadedAt: now,
      updatedAt: now,
    };
    if (tData.uploadMode === "segmented") {
      updateFields.uploadedSegments = Number(tData.totalSegments || 1);
    }
    tx.update(loaded.ref, updateFields);
  });

  await sendCloudWakeupPush(
      db,
      data.receiverDeviceId,
      transferId,
      "ready_for_download",
  );

  return {
    transferId: transferId,
    state: "ready_for_download",
    expectedEncryptedSize: data.expectedEncryptedSize,
  };
}

/**
 * POST /v1/getDownloadUrl
 * Receiver obtains a short-lived presigned GET URL to download encrypted tail.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Presigned GET URL and metadata.
 */
async function handleGetDownloadUrl(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  const isAuthorizedReceiver = data.receiverDeviceId ?
    data.receiverDeviceId === ctx.deviceId :
    data.senderDeviceId !== ctx.deviceId;
  if (!isAuthorizedReceiver) {
    throw new HttpError(
        403,
        "ROLE_MISMATCH",
        "Only the transfer receiver may request a download URL.",
    );
  }
  if (data.state !== "ready_for_download" || data.objectDeleted) {
    throw new HttpError(
        409,
        "NOT_READY_FOR_DOWNLOAD",
        `Transfer is not ready for download (state=${data.state}).`,
    );
  }

  const grant = await r2.createDownloadUrl(data.r2ObjectKey);
  return {
    transferId: transferId,
    downloadUrl: grant.url,
    expiresInSeconds: grant.expiresInSeconds,
    totalFileSize: data.totalFileSize,
    acknowledgedOffset: data.acknowledgedOffset,
    remainingBytes: data.remainingBytes,
    expectedEncryptedSize: data.expectedEncryptedSize,
    encryption: data.encryption,
  };
}

/**
 * POST /v1/acknowledgeCloudReceipt
 * Receiver confirms decryption, append, and full-file integrity verification.
 * Deletes the R2 object and marks the transfer completed.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Completion confirmation.
 */
async function handleAcknowledgeCloudReceipt(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  const isAuthorizedReceiver = data.receiverDeviceId ?
    data.receiverDeviceId === ctx.deviceId :
    data.senderDeviceId !== ctx.deviceId;
  if (!isAuthorizedReceiver) {
    throw new HttpError(
        403,
        "ROLE_MISMATCH",
        "Only the transfer receiver may acknowledge receipt.",
    );
  }
  if (data.state === "completed" && data.objectDeleted) {
    return {
      transferId: transferId,
      state: "completed",
      objectDeleted: true,
    };
  }
  if (
    data.state !== "ready_for_download" &&
    data.state !== "completed"
  ) {
    throw new HttpError(
        409,
        "INVALID_TRANSFER_STATE",
        `Cannot acknowledge receipt in state '${data.state}'.`,
    );
  }

  await cleanupR2Artifacts(data);

  const now = admin.firestore.Timestamp.now();
  await loaded.ref.update({
    state: "completed",
    objectDeleted: true,
    r2UploadId: null,
    completedAt: now,
    updatedAt: now,
  });

  await sendCloudWakeupPush(
      db,
      data.senderDeviceId,
      transferId,
      "completed",
  );

  return {
    transferId: transferId,
    state: "completed",
    objectDeleted: true,
  };
}

/**
 * POST /v1/cancelCloudTransfer
 * Cancels a transfer, aborts R2 multipart upload / deletes object, and releases
 * any un-committed quota reservation only after R2 cleanup succeeds.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Cancellation confirmation.
 */
async function handleCancelCloudTransfer(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  if (data.state === "completed") {
    return {
      transferId: transferId,
      state: "completed",
      objectDeleted: data.objectDeleted === true,
    };
  }

  // Confirm R2 abort/deletion BEFORE releasing any quota reservation.
  await cleanupR2Artifacts(data);

  const now = admin.firestore.Timestamp.now();
  const reason = typeof body.reason === "string" ?
    body.reason.slice(0, 200) : "cancelled_by_user";

  const releaseInfo = await db.runTransaction(async (tx) => {
    const snap = await tx.get(loaded.ref);
    const current = snap.data() || {};
    if (current.state === "completed") {
      return null;
    }
    const shouldRelease = !current.quotaCommitted &&
      Number(current.quotaReservedBytes || 0) > 0;
    const toRelease = shouldRelease ? {
      quotaDate: current.quotaDate,
      bytes: Number(current.quotaReservedBytes || 0),
    } : null;

    tx.update(loaded.ref, {
      state: "cancelled",
      r2UploadId: null,
      objectDeleted: true,
      quotaReservedBytes: 0,
      errorCode: "CANCELLED",
      errorMessage: reason,
      cancelledBy: ctx.deviceId,
      updatedAt: now,
    });
    return toRelease;
  });

  if (releaseInfo) {
    await releaseQuotaReservation(
        db,
        ctx.pairingId,
        releaseInfo.quotaDate,
        releaseInfo.bytes,
    );
  }

  await sendCloudWakeupPush(
      db,
      ctx.peerDeviceId,
      transferId,
      "cancelled",
  );

  return {
    transferId: transferId,
    state: "cancelled",
    objectDeleted: true,
  };
}

/**
 * POST /v1/deleteTransferObject
 * Explicit cleanup endpoint for completed, cancelled, or failed transfers.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @param {object} body Request body.
 * @return {Promise<object>} Deletion result.
 */
async function handleDeleteTransferObject(db, ctx, body) {
  const transferId = requireValidTransferId(body.transferId);
  const loaded = await loadOwnedTransfer(db, transferId, ctx.pairingId);
  const data = loaded.data;

  if (
    data.state !== "completed" &&
    data.state !== "cancelled" &&
    data.state !== "failed" &&
    data.state !== "expired"
  ) {
    throw new HttpError(
        409,
        "TRANSFER_STILL_ACTIVE",
        "Use cancelCloudTransfer to abort an active transfer.",
    );
  }

  await cleanupR2Artifacts(data);

  const releaseInfo = await db.runTransaction(async (tx) => {
    const snap = await tx.get(loaded.ref);
    const current = snap.data() || {};
    const shouldRelease = !current.quotaCommitted &&
      Number(current.quotaReservedBytes || 0) > 0;
    const toRelease = shouldRelease ? {
      quotaDate: current.quotaDate,
      bytes: Number(current.quotaReservedBytes || 0),
    } : null;

    tx.update(loaded.ref, {
      objectDeleted: true,
      r2UploadId: null,
      quotaReservedBytes: 0,
      updatedAt: admin.firestore.Timestamp.now(),
    });
    return toRelease;
  });

  if (releaseInfo) {
    await releaseQuotaReservation(
        db,
        ctx.pairingId,
        releaseInfo.quotaDate,
        releaseInfo.bytes,
    );
  }

  return {
    transferId: transferId,
    objectDeleted: true,
  };
}

/**
 * POST /v1/getQuotaStatus
 * Returns current UTC day cloud allowance status for the authenticated pairing.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} ctx Authenticated caller context.
 * @return {Promise<object>} Quota summary.
 */
async function handleGetQuotaStatus(db, ctx) {
  const dayWindow = getUtcDayWindow();
  const snap = await db
      .collection(QUOTA_COLLECTION)
      .doc(`${ctx.pairingId}_${dayWindow.dateKey}`)
      .get();
  const data = snap.exists ? snap.data() : {};
  const bytesUsed = Number(data.bytesUsed || 0);
  const bytesReserved = Number(data.bytesReserved || 0);
  const remainingAllowance = Math.max(
      0,
      DAILY_QUOTA_LIMIT_BYTES - bytesUsed - bytesReserved,
  );
  return {
    date: dayWindow.dateKey,
    dailyLimit: DAILY_QUOTA_LIMIT_BYTES,
    bytesUsed: bytesUsed,
    bytesReserved: bytesReserved,
    remainingAllowance: remainingAllowance,
    resetAtUtc: dayWindow.resetAtUtc,
  };
}

/**
 * Normalizes incoming Express/Firebase HTTP path to "/v1/<operation>".
 * @param {object} req HTTP request.
 * @return {string} Normalized route path.
 */
function normalizeRoutePath(req) {
  const raw = (req.path || req.url || "").split("?")[0];
  const trimmed = raw.replace(/\/+$/, "");
  return trimmed || "/";
}

/**
 * Main HTTPS router handler for the single cloudTransfer Gen 2 function.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} req Firebase Functions HTTP request.
 * @param {object} res Firebase Functions HTTP response.
 * @return {Promise<void>}
 */
async function handleCloudTransferHttp(db, req, res) {
  res.set("Cache-Control", "no-store");
  if (req.method !== "POST") {
    res.status(405).json({
      error: {
        code: "METHOD_NOT_ALLOWED",
        message: "Only POST requests are supported.",
      },
    });
    return;
  }

  const routePath = normalizeRoutePath(req);
  try {
    let result;
    if (routePath === "/v1/registerDevice") {
      result = await handleRegisterDevice(db, req, routePath);
    } else {
      const ctx = await authenticateDeviceRequest(db, req, routePath);
      const body = req.body || {};

      switch (routePath) {
        case "/v1/requestCloudContinue":
          result = await handleRequestCloudContinue(db, ctx, body);
          break;
        case "/v1/confirmReceiverOffset":
          result = await handleConfirmReceiverOffset(db, ctx, body);
          break;
        case "/v1/createCloudTransfer":
          result = await handleCreateCloudTransfer(db, ctx, body);
          break;
        case "/v1/getUploadUrl":
          result = await handleGetUploadUrl(db, ctx, body);
          break;
        case "/v1/getUploadPartUrls":
          result = await handleGetUploadPartUrls(db, ctx, body);
          break;
        case "/v1/getSegmentUploadUrls":
          result = await handleGetSegmentUploadUrls(db, ctx, body);
          break;
        case "/v1/markSegmentUploaded":
          result = await handleMarkSegmentUploaded(db, ctx, body);
          break;
        case "/v1/getSegmentDownloadUrls":
          result = await handleGetSegmentDownloadUrls(db, ctx, body);
          break;
        case "/v1/completeCloudUpload":
          result = await handleCompleteCloudUpload(db, ctx, body);
          break;
        case "/v1/getDownloadUrl":
          result = await handleGetDownloadUrl(db, ctx, body);
          break;
        case "/v1/acknowledgeCloudReceipt":
          result = await handleAcknowledgeCloudReceipt(db, ctx, body);
          break;
        case "/v1/cancelCloudTransfer":
          result = await handleCancelCloudTransfer(db, ctx, body);
          break;
        case "/v1/deleteTransferObject":
          result = await handleDeleteTransferObject(db, ctx, body);
          break;
        case "/v1/getQuotaStatus":
          result = await handleGetQuotaStatus(db, ctx);
          break;
        default:
          throw new HttpError(
              404,
              "UNKNOWN_OPERATION",
              `Unknown operation: ${routePath}`,
          );
      }
    }

    res.status(200).json(result);
  } catch (err) {
    if (err instanceof HttpError) {
      res.status(err.status).json({
        error: {
          code: err.code,
          message: err.message,
          details: err.details,
        },
      });
      return;
    }
    console.error(`cloudTransfer error on ${routePath}:`, err);
    res.status(500).json({
      error: {
        code: "INTERNAL_ERROR",
        message: "Internal server error processing cloud transfer request.",
      },
    });
  }
}

/**
 * Scheduled maintenance job:
 * 1. Aborts stale uploading transfers (> 2h) and expires transfers (> 24h),
 *    deleting R2 objects and releasing un-committed quota reservations.
 * 2. Deletes old cloudTransfers documents (> 48h).
 * 3. Deletes expired auth nonces.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @return {Promise<void>}
 */
async function runScheduledCloudCleanup(db) {
  const nowMs = Date.now();
  const nowTs = admin.firestore.Timestamp.fromMillis(nowMs);
  const staleUploadCutoff = admin.firestore.Timestamp.fromMillis(
      nowMs - STALE_UPLOAD_TTL_MS,
  );
  const deleteDocCutoff = admin.firestore.Timestamp.fromMillis(
      nowMs - RECORD_RETENTION_MS,
  );

  // 1. Abort stale uploading/streaming uploads older than 2 hours
  const staleUploads = await db
      .collection(TRANSFERS_COLLECTION)
      .where("state", "in", ["uploading", "streaming"])
      .where("updatedAt", "<", staleUploadCutoff)
      .limit(50)
      .get();

  for (let i = 0; i < staleUploads.docs.length; i++) {
    const doc = staleUploads.docs[i];
    const data = doc.data() || {};
    try {
      await cleanupR2Artifacts(data);
      const shouldRelease = !data.quotaCommitted &&
        Number(data.quotaReservedBytes || 0) > 0;
      await doc.ref.update({
        state: "expired",
        r2UploadId: null,
        objectDeleted: true,
        quotaReservedBytes: 0,
        errorCode: "UPLOAD_EXPIRED",
        errorMessage: "Upload abandoned and cleaned up.",
        updatedAt: nowTs,
      });
      if (shouldRelease) {
        await releaseQuotaReservation(
            db,
            data.pairingId,
            data.quotaDate,
            Number(data.quotaReservedBytes || 0),
        );
      }
    } catch (err) {
      console.error(`Failed cleaning stale upload ${doc.id}:`, err);
    }
  }

  // 2. Clean up expired transfers whose R2 object was not yet deleted
  const expiredTransfers = await db
      .collection(TRANSFERS_COLLECTION)
      .where("expiresAt", "<", nowTs)
      .limit(100)
      .get();

  for (let i = 0; i < expiredTransfers.docs.length; i++) {
    const doc = expiredTransfers.docs[i];
    const data = doc.data() || {};
    try {
      if (!data.objectDeleted && data.r2ObjectKey) {
        await cleanupR2Artifacts(data);
      }
      const shouldRelease = !data.quotaCommitted &&
        Number(data.quotaReservedBytes || 0) > 0;
      const shouldDeleteDoc = data.updatedAt &&
        data.updatedAt.toMillis() < deleteDocCutoff.toMillis();

      if (shouldDeleteDoc) {
        await doc.ref.delete();
      } else if (!data.objectDeleted || data.state === "ready_for_download" ||
        data.state === "awaiting_offset" ||
        data.state === "requested_by_receiver") {
        await doc.ref.update({
          state: data.state === "completed" ? "completed" : "expired",
          r2UploadId: null,
          objectDeleted: true,
          quotaReservedBytes: 0,
          updatedAt: nowTs,
        });
      }

      if (shouldRelease) {
        await releaseQuotaReservation(
            db,
            data.pairingId,
            data.quotaDate,
            Number(data.quotaReservedBytes || 0),
        );
      }
    } catch (err) {
      console.error(`Failed cleaning expired transfer ${doc.id}:`, err);
    }
  }

  // 3. Prune expired replay-protection nonces
  const expiredNonces = await db
      .collection(NONCE_COLLECTION)
      .where("expiresAt", "<", nowTs)
      .limit(200)
      .get();

  if (!expiredNonces.empty) {
    const batch = db.batch();
    expiredNonces.docs.forEach((doc) => batch.delete(doc.ref));
    await batch.commit();
  }
}

module.exports = {
  DAILY_QUOTA_LIMIT_BYTES,
  CLSC1_CHUNK_SIZE_BYTES,
  CLSC1_CHUNK_OVERHEAD_BYTES,
  CLSC1_PART_SIZE_BYTES,
  handleCloudTransferHttp,
  runScheduledCloudCleanup,
};
