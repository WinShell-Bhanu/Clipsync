const crypto = require("crypto");
const admin = require("firebase-admin");

const MAX_CLOCK_SKEW_MS = 5 * 60 * 1000; // 5 minutes
const NONCE_TTL_MS = 10 * 60 * 1000; // 10 minutes
const AUTH_COLLECTION = "cloudPairingAuth";
const NONCE_COLLECTION = "cloudAuthNonces";

/**
 * Structured HTTP error for clean API responses.
 */
class HttpError extends Error {
  /**
   * @param {number} status HTTP status code.
   * @param {string} code Machine-readable error code.
   * @param {string} message Human-readable error message.
   * @param {object} [details] Optional structured details.
   */
  constructor(status, code, message, details) {
    super(message);
    this.status = status;
    this.code = code;
    this.details = details || null;
  }
}

/**
 * Reads a case-insensitive header value from the request.
 * @param {object} req Express/Firebase HTTP request.
 * @param {string} headerName Lowercase header name.
 * @return {string} Trimmed header value or empty string.
 */
function getHeader(req, headerName) {
  if (!req || !req.headers) return "";
  const val = req.headers[headerName.toLowerCase()];
  if (Array.isArray(val)) return String(val[0] || "").trim();
  return val ? String(val).trim() : "";
}

/**
 * Builds the canonical request string signed by the client's P-256 private key.
 * Format:
 *   METHOD\nPATH\nTIMESTAMP_MS\nNONCE\nPAIRING_ID\nDEVICE_ID\nBODY_SHA256_HEX
 * @param {object} params Canonical inputs.
 * @return {Buffer} UTF-8 canonical payload bytes.
 */
function buildCanonicalString(params) {
  const canonical = [
    params.method.toUpperCase(),
    params.path,
    params.timestamp,
    params.nonce,
    params.pairingId,
    params.deviceId,
    params.bodySha256Hex,
  ].join("\n");
  return Buffer.from(canonical, "utf8");
}

/**
 * Computes lowercase SHA-256 hex digest of raw request body bytes.
 * @param {object} req Firebase Functions HTTP request.
 * @return {string} Lowercase hex SHA-256.
 */
function computeBodySha256Hex(req) {
  let rawBuf;
  if (Buffer.isBuffer(req.rawBody)) {
    rawBuf = req.rawBody;
  } else if (typeof req.rawBody === "string") {
    rawBuf = Buffer.from(req.rawBody, "utf8");
  } else if (req.body && typeof req.body === "object") {
    rawBuf = Buffer.from(JSON.stringify(req.body), "utf8");
  } else {
    rawBuf = Buffer.alloc(0);
  }
  return crypto.createHash("sha256").update(rawBuf).digest("hex");
}

/**
 * Verifies an ECDSA P-256 SHA-256 DER signature using an X.509 SPKI public key.
 * @param {string} publicKeySpkiBase64 Base64-encoded SPKI DER public key.
 * @param {Buffer} messageBytes Canonical message bytes.
 * @param {string} signatureDerBase64 Base64-encoded ASN.1 DER signature.
 * @return {boolean} True if signature is valid.
 */
function verifyP256Signature(
    publicKeySpkiBase64,
    messageBytes,
    signatureDerBase64,
) {
  try {
    const spkiDer = Buffer.from(publicKeySpkiBase64, "base64");
    const sigDer = Buffer.from(signatureDerBase64, "base64");
    if (spkiDer.length < 32 || sigDer.length < 16) {
      return false;
    }
    const keyObj = crypto.createPublicKey({
      key: spkiDer,
      format: "der",
      type: "spki",
    });
    if (keyObj.asymmetricKeyType !== "ec") {
      return false;
    }
    return crypto.verify("sha256", messageBytes, keyObj, sigDer);
  } catch (err) {
    return false;
  }
}

/**
 * Optionally verifies Firebase Auth ID token and App Check token if provided
 * or enforced via environment variables.
 * @param {object} req HTTP request.
 * @return {Promise<{uid: (string|null), appCheckVerified: boolean}>}
 */
async function verifyPlatformTokens(req) {
  let uid = null;
  let appCheckVerified = false;

  const authHeader = getHeader(req, "authorization");
  if (authHeader.startsWith("Bearer ")) {
    const idToken = authHeader.slice(7).trim();
    if (idToken) {
      try {
        const decoded = await admin.auth().verifyIdToken(idToken);
        uid = decoded.uid || null;
      } catch (err) {
        throw new HttpError(
            401,
            "INVALID_AUTH_TOKEN",
            "Firebase Authentication token verification failed.",
        );
      }
    }
  } else if (process.env.REQUIRE_FIREBASE_AUTH === "true") {
    throw new HttpError(
        401,
        "AUTH_REQUIRED",
        "Firebase Authentication token is required.",
    );
  }

  const appCheckToken = getHeader(req, "x-firebase-appcheck");
  if (appCheckToken) {
    try {
      await admin.appCheck().verifyToken(appCheckToken);
      appCheckVerified = true;
    } catch (err) {
      throw new HttpError(
          401,
          "INVALID_APP_CHECK",
          "Firebase App Check verification failed.",
      );
    }
  } else if (process.env.REQUIRE_APP_CHECK === "true") {
    throw new HttpError(
        401,
        "APP_CHECK_REQUIRED",
        "Firebase App Check token is required.",
    );
  }

  return {uid: uid, appCheckVerified: appCheckVerified};
}

/**
 * Verifies replay protection timestamp and single-use nonce.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {string} pairingId Pairing ID.
 * @param {string} deviceId Device ID.
 * @param {string} timestampStr Epoch millis string.
 * @param {string} nonce Request UUID/nonce.
 * @return {Promise<void>}
 */
async function assertFreshNonce(db, pairingId, deviceId, timestampStr, nonce) {
  const ts = Number(timestampStr);
  if (!Number.isFinite(ts) || Math.abs(Date.now() - ts) > MAX_CLOCK_SKEW_MS) {
    throw new HttpError(
        401,
        "STALE_TIMESTAMP",
        "Request timestamp is missing or outside the allowed clock skew.",
    );
  }
  if (!nonce || nonce.length < 8 || nonce.length > 128) {
    throw new HttpError(
        401,
        "INVALID_NONCE",
        "Request nonce is missing or invalid.",
    );
  }

  const nonceHash = crypto
      .createHash("sha256")
      .update(`${pairingId}|${deviceId}|${nonce}`)
      .digest("hex");
  const nonceRef = db.collection(NONCE_COLLECTION).doc(nonceHash);

  try {
    await nonceRef.create({
      pairingId: pairingId,
      deviceId: deviceId,
      createdAt: admin.firestore.Timestamp.now(),
      expiresAt: admin.firestore.Timestamp.fromMillis(
          Date.now() + NONCE_TTL_MS,
      ),
    });
  } catch (err) {
    // Firestore ALREADY_EXISTS code is 6
    if (err && (err.code === 6 || err.code === "already-exists")) {
      throw new HttpError(
          401,
          "REPLAY_DETECTED",
          "Request nonce has already been used.",
      );
    }
    throw err;
  }
}

/**
 * Loads pairings/{pairingId} (hybrid mode) or falls back to server-only
 * cloudPairingAuth/{pairingId} (local-only pairing mode) and resolves caller
 * role and peer device ID.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {string} pairingId Pairing ID.
 * @param {string} deviceId Requesting device ID.
 * @param {object} [authDataOpt] Optional already-loaded cloudPairingAuth doc.
 * @return {Promise<{pairingData: object, role: string, peerDeviceId: string}>}
 */
async function loadPairingAndRole(db, pairingId, deviceId, authDataOpt) {
  if (!pairingId || pairingId.length > 128) {
    throw new HttpError(400, "INVALID_PAIRING_ID", "Invalid pairingId.");
  }
  if (!deviceId || deviceId.length > 256) {
    throw new HttpError(400, "INVALID_DEVICE_ID", "Invalid deviceId.");
  }

  let pairingData = null;
  if (authDataOpt && authDataOpt.macDeviceId && authDataOpt.androidDeviceId) {
    pairingData = {
      macDeviceId: authDataOpt.macDeviceId,
      androidDeviceId: authDataOpt.androidDeviceId,
      localModePairing: true,
    };
  }
  if (!pairingData) {
    const pairingSnap = await db.collection("pairings").doc(pairingId).get();
    if (pairingSnap.exists) {
      pairingData = pairingSnap.data() || {};
    } else {
      let authData = authDataOpt;
      if (!authData) {
        const authSnap = await db
            .collection(AUTH_COLLECTION)
            .doc(pairingId)
            .get();
        if (authSnap.exists) {
          authData = authSnap.data() || {};
        }
      }
      if (authData && authData.devices) {
        let macId = authData.macDeviceId || "";
        let androidId = authData.androidDeviceId || "";
        const devKeys = Object.keys(authData.devices);
        for (let i = 0; i < devKeys.length; i++) {
          const k = devKeys[i];
          const rec = authData.devices[k];
          if (rec && rec.role === "mac" && !macId) macId = k;
          if (rec && rec.role === "android" && !androidId) androidId = k;
        }
        pairingData = {
          macDeviceId: macId,
          androidDeviceId: androidId,
          localModePairing: true,
        };
      }
    }
  }

  if (!pairingData) {
    throw new HttpError(
        403,
        "PAIRING_NOT_FOUND",
        "Pairing does not exist in this regional project.",
    );
  }

  const macDeviceId = pairingData.macDeviceId || pairingData.macId || "";
  const androidDeviceId = pairingData.androidDeviceId || "";

  let role = null;
  let peerDeviceId = null;

  if (macDeviceId && deviceId === macDeviceId) {
    role = "mac";
    peerDeviceId = androidDeviceId;
  } else if (androidDeviceId && deviceId === androidDeviceId) {
    role = "android";
    peerDeviceId = macDeviceId;
  }

  if (!role) {
    throw new HttpError(
        403,
        "DEVICE_NOT_IN_PAIRING",
        "Device does not belong to the specified pairing.",
    );
  }

  return {
    pairingData: pairingData,
    role: role,
    peerDeviceId: peerDeviceId || "",
  };
}

/**
 * Extracts and validates signed request headers.
 * @param {object} req HTTP request.
 * @param {string} routePath Normalized route path (e.g. "/v1/getDownloadUrl").
 * @return {object} Parsed header metadata and canonical message bytes.
 */
function parseSignedHeaders(req, routePath) {
  const pairingId = getHeader(req, "x-clipsync-pairing-id");
  const deviceId = getHeader(req, "x-clipsync-device-id");
  const timestamp = getHeader(req, "x-clipsync-timestamp");
  const nonce = getHeader(req, "x-clipsync-nonce");
  const signature = getHeader(req, "x-clipsync-signature");

  if (!pairingId || !deviceId || !timestamp || !nonce || !signature) {
    throw new HttpError(
        401,
        "MISSING_AUTH_HEADERS",
        "Required ClipSync device authentication headers are missing.",
    );
  }

  const bodySha256Hex = computeBodySha256Hex(req);
  const canonicalBytes = buildCanonicalString({
    method: req.method || "POST",
    path: routePath,
    timestamp: timestamp,
    nonce: nonce,
    pairingId: pairingId,
    deviceId: deviceId,
    bodySha256Hex: bodySha256Hex,
  });

  return {
    pairingId: pairingId,
    deviceId: deviceId,
    timestamp: timestamp,
    nonce: nonce,
    signature: signature,
    canonicalBytes: canonicalBytes,
  };
}

/**
 * Registers or verifies a device's ECDSA P-256 public key in server-only
 * cloudPairingAuth/{pairingId}, bound via SHA-256(HKDF pairing proof).
 * The raw pairing secret is NEVER sent to or stored by Firebase Functions.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} req HTTP request.
 * @param {string} routePath Route path.
 * @return {Promise<object>} Registration result.
 */
async function handleRegisterDevice(db, req, routePath) {
  const platformAuth = await verifyPlatformTokens(req);
  const headers = parseSignedHeaders(req, routePath);
  const body = req.body || {};

  const publicKeySpkiBase64 = typeof body.publicKeySpkiBase64 === "string" ?
    body.publicKeySpkiBase64.trim() : "";
  const pairingProofHex = typeof body.pairingProofHex === "string" ?
    body.pairingProofHex.trim().toLowerCase() : "";

  if (!publicKeySpkiBase64 || !/^[0-9a-f]{64}$/.test(pairingProofHex)) {
    throw new HttpError(
        400,
        "INVALID_REGISTRATION_PAYLOAD",
        "Valid publicKeySpkiBase64 and 64-hex pairingProofHex are required.",
    );
  }

  if (
    !/^[A-Za-z0-9._-]{8,128}$/.test(headers.pairingId) ||
    !headers.deviceId ||
    headers.deviceId.length > 256 ||
    headers.deviceId.includes("/")
  ) {
    throw new HttpError(
        400,
        "INVALID_IDENTIFIER",
        "Invalid pairingId or deviceId format.",
    );
  }

  // Verify the caller actually possesses the private key for the submitted key.
  const sigValid = verifyP256Signature(
      publicKeySpkiBase64,
      headers.canonicalBytes,
      headers.signature,
  );
  if (!sigValid) {
    throw new HttpError(
        401,
        "INVALID_SIGNATURE",
        "Self-signed device registration signature verification failed.",
    );
  }

  // Validate pairing existence & role BEFORE writing to cloudAuthNonces
  // so unauthenticated callers cannot spam nonce documents.
  let resolvedRole = null;
  let resolvedMacId = "";
  let resolvedAndroidId = "";

  const pairingSnap = await db
      .collection("pairings")
      .doc(headers.pairingId)
      .get();

  if (pairingSnap.exists) {
    const pData = pairingSnap.data() || {};
    resolvedMacId = pData.macDeviceId || pData.macId || "";
    resolvedAndroidId = pData.androidDeviceId || "";
    if (headers.deviceId === resolvedMacId) {
      resolvedRole = "mac";
    } else if (headers.deviceId === resolvedAndroidId) {
      resolvedRole = "android";
    } else {
      throw new HttpError(
          403,
          "DEVICE_NOT_IN_PAIRING",
          "Device does not belong to the specified pairing.",
      );
    }
  } else {
    // Local-only mode pairings have no Firestore `pairings` doc; bind devices
    // via cryptographic pairingProofHex (derived from the shared QR secret).
    const bodyRole = typeof body.role === "string" ? body.role.trim() : "";
    const bodyPeerId = typeof body.peerDeviceId === "string" ?
      body.peerDeviceId.trim() : "";
    if (bodyRole !== "mac" && bodyRole !== "android") {
      throw new HttpError(
          403,
          "PAIRING_NOT_FOUND",
          "Pairing not found; specify role ('mac' or 'android') for local.",
      );
    }
    resolvedRole = bodyRole;
    if (bodyRole === "mac") {
      resolvedMacId = headers.deviceId;
      resolvedAndroidId = bodyPeerId;
    } else {
      resolvedAndroidId = headers.deviceId;
      resolvedMacId = bodyPeerId;
    }
  }

  await assertFreshNonce(
      db,
      headers.pairingId,
      headers.deviceId,
      headers.timestamp,
      headers.nonce,
  );

  // Hash the HKDF-derived pairing proof; never persist the proof itself.
  const proofHashHex = crypto
      .createHash("sha256")
      .update(Buffer.from(pairingProofHex, "hex"))
      .digest("hex");

  const authRef = db.collection(AUTH_COLLECTION).doc(headers.pairingId);
  await db.runTransaction(async (tx) => {
    const snap = await tx.get(authRef);
    const now = admin.firestore.Timestamp.now();

    if (!snap.exists) {
      const devices = {};
      devices[headers.deviceId] = {
        role: resolvedRole,
        publicKeySpkiBase64: publicKeySpkiBase64,
        uid: platformAuth.uid,
        registeredAt: now,
        updatedAt: now,
      };
      tx.set(authRef, {
        pairingId: headers.pairingId,
        pairingProofHash: proofHashHex,
        macDeviceId: resolvedMacId || null,
        androidDeviceId: resolvedAndroidId || null,
        devices: devices,
        createdAt: now,
        updatedAt: now,
      });
      return;
    }

    const data = snap.data() || {};
    const storedHashBuf = Buffer.from(data.pairingProofHash || "", "hex");
    const incomingHashBuf = Buffer.from(proofHashHex, "hex");
    const proofMatches = storedHashBuf.length === incomingHashBuf.length &&
      storedHashBuf.length === 32 &&
      crypto.timingSafeEqual(storedHashBuf, incomingHashBuf);

    if (!proofMatches) {
      throw new HttpError(
          403,
          "PAIRING_PROOF_MISMATCH",
          "Pairing proof does not match the registered pairing.",
      );
    }

    const devices = data.devices || {};
    const existingDevice = devices[headers.deviceId];
    devices[headers.deviceId] = {
      role: resolvedRole,
      publicKeySpkiBase64: publicKeySpkiBase64,
      uid: platformAuth.uid,
      registeredAt: (existingDevice && existingDevice.registeredAt) || now,
      updatedAt: now,
    };

    tx.update(authRef, {
      macDeviceId: resolvedMacId || data.macDeviceId || null,
      androidDeviceId: resolvedAndroidId || data.androidDeviceId || null,
      devices: devices,
      updatedAt: now,
    });
  });

  return {
    registered: true,
    pairingId: headers.pairingId,
    deviceId: headers.deviceId,
    role: resolvedRole,
  };
}

/**
 * Authenticates every operational cloud fallback API request.
 * @param {FirebaseFirestore.Firestore} db Firestore instance.
 * @param {object} req HTTP request.
 * @param {string} routePath Normalized route path.
 * @return {Promise<object>} Verified caller context.
 */
async function authenticateDeviceRequest(db, req, routePath) {
  const platformAuth = await verifyPlatformTokens(req);
  const headers = parseSignedHeaders(req, routePath);

  const authSnap = await db
      .collection(AUTH_COLLECTION)
      .doc(headers.pairingId)
      .get();

  if (!authSnap.exists) {
    throw new HttpError(
        401,
        "DEVICE_NOT_REGISTERED",
        "Device cloud key is not registered for this pairing.",
    );
  }

  const authData = authSnap.data() || {};
  const devices = authData.devices || {};
  const deviceRecord = devices[headers.deviceId];

  if (!deviceRecord || !deviceRecord.publicKeySpkiBase64) {
    throw new HttpError(
        401,
        "DEVICE_NOT_REGISTERED",
        "Calling device is not registered for this pairing.",
    );
  }

  const sigValid = verifyP256Signature(
      deviceRecord.publicKeySpkiBase64,
      headers.canonicalBytes,
      headers.signature,
  );
  if (!sigValid) {
    throw new HttpError(
        401,
        "INVALID_SIGNATURE",
        "Device request signature verification failed.",
    );
  }

  await assertFreshNonce(
      db,
      headers.pairingId,
      headers.deviceId,
      headers.timestamp,
      headers.nonce,
  );

  const pairingInfo = await loadPairingAndRole(
      db,
      headers.pairingId,
      headers.deviceId,
      authData,
  );

  return {
    pairingId: headers.pairingId,
    deviceId: headers.deviceId,
    role: pairingInfo.role,
    peerDeviceId: pairingInfo.peerDeviceId,
    pairingData: pairingInfo.pairingData,
    uid: platformAuth.uid,
    appCheckVerified: platformAuth.appCheckVerified,
  };
}

module.exports = {
  HttpError,
  AUTH_COLLECTION,
  NONCE_COLLECTION,
  handleRegisterDevice,
  authenticateDeviceRequest,
  buildCanonicalString,
  verifyP256Signature,
};
