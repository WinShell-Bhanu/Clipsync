const {defineSecret} = require("firebase-functions/params");

const R2_ACCOUNT_ID = defineSecret("R2_ACCOUNT_ID");
const R2_ACCESS_KEY_ID = defineSecret("R2_ACCESS_KEY_ID");
const R2_SECRET_ACCESS_KEY = defineSecret("R2_SECRET_ACCESS_KEY");
const R2_BUCKET_NAME = defineSecret("R2_BUCKET_NAME");

const R2_SECRETS = [
  R2_ACCOUNT_ID,
  R2_ACCESS_KEY_ID,
  R2_SECRET_ACCESS_KEY,
  R2_BUCKET_NAME,
];

const DEFAULT_URL_EXPIRY_SECONDS = 900; // 15 minutes

let cachedClient = null;
let cachedEndpoint = null;

/**
 * Lazy-loads AWS SDK S3 packages so existing non-R2 functions still boot
 * cleanly even before R2 dependencies are installed.
 * @return {object} S3 SDK exports.
 */
function loadAwsSdk() {
  const s3 = require("@aws-sdk/client-s3");
  const presigner = require("@aws-sdk/s3-request-presigner");
  return {
    S3Client: s3.S3Client,
    PutObjectCommand: s3.PutObjectCommand,
    GetObjectCommand: s3.GetObjectCommand,
    HeadObjectCommand: s3.HeadObjectCommand,
    ListObjectsV2Command: s3.ListObjectsV2Command,
    DeleteObjectCommand: s3.DeleteObjectCommand,
    DeleteObjectsCommand: s3.DeleteObjectsCommand,
    CreateMultipartUploadCommand: s3.CreateMultipartUploadCommand,
    UploadPartCommand: s3.UploadPartCommand,
    CompleteMultipartUploadCommand: s3.CompleteMultipartUploadCommand,
    AbortMultipartUploadCommand: s3.AbortMultipartUploadCommand,
    getSignedUrl: presigner.getSignedUrl,
  };
}

/**
 * Reads the configured private R2 bucket name from Secret Manager.
 * @return {string} Bucket name.
 */
function getBucketName() {
  const bucket = (R2_BUCKET_NAME.value() || "").trim();
  if (!bucket) {
    throw new Error("R2_BUCKET_NAME secret is not configured.");
  }
  return bucket;
}

/**
 * Returns a cached S3Client configured for Cloudflare R2.
 * Disables automatic CRC32 checksum headers on presigned URLs so native
 * URLSession and OkHttp clients upload cleanly without signature mismatches.
 * @return {object} S3Client instance.
 */
function getS3Client() {
  const accountId = (R2_ACCOUNT_ID.value() || "").trim();
  const accessKeyId = (R2_ACCESS_KEY_ID.value() || "").trim();
  const secretAccessKey = (R2_SECRET_ACCESS_KEY.value() || "").trim();

  if (!accountId || !accessKeyId || !secretAccessKey) {
    throw new Error("Cloudflare R2 credentials are not configured.");
  }

  const endpoint = `https://${accountId}.r2.cloudflarestorage.com`;
  if (cachedClient && cachedEndpoint === endpoint) {
    return cachedClient;
  }

  const sdk = loadAwsSdk();
  cachedClient = new sdk.S3Client({
    region: "auto",
    endpoint: endpoint,
    forcePathStyle: true,
    requestChecksumCalculation: "WHEN_REQUIRED",
    responseChecksumValidation: "WHEN_REQUIRED",
    credentials: {
      accessKeyId: accessKeyId,
      secretAccessKey: secretAccessKey,
    },
  });
  cachedEndpoint = endpoint;
  return cachedClient;
}

/**
 * Generates a short-lived presigned PUT URL for single-request uploads.
 * @param {string} objectKey Server-controlled R2 object key.
 * @param {number} contentLength Exact encrypted byte length.
 * @param {number} [expiresInSeconds] Expiration in seconds.
 * @return {Promise<{url: string, expiresInSeconds: number}>}
 */
async function createSinglePutUrl(objectKey, contentLength, expiresInSeconds) {
  const expiry = expiresInSeconds || DEFAULT_URL_EXPIRY_SECONDS;
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const commandInput = {
    Bucket: getBucketName(),
    Key: objectKey,
  };
  if (Number.isSafeInteger(contentLength) && contentLength > 0) {
    commandInput.ContentLength = contentLength;
  }
  const command = new sdk.PutObjectCommand(commandInput);
  const url = await sdk.getSignedUrl(client, command, {expiresIn: expiry});
  return {url: url, expiresInSeconds: expiry};
}

/**
 * Initiates an R2 multipart upload.
 * @param {string} objectKey Server-controlled R2 object key.
 * @return {Promise<string>} R2 UploadId.
 */
async function createMultipartUpload(objectKey) {
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const command = new sdk.CreateMultipartUploadCommand({
    Bucket: getBucketName(),
    Key: objectKey,
    ContentType: "application/octet-stream",
  });
  const response = await client.send(command);
  if (!response || !response.UploadId) {
    throw new Error("R2 CreateMultipartUpload did not return UploadId.");
  }
  return response.UploadId;
}

/**
 * Generates presigned UploadPart URLs for the requested part numbers.
 * @param {string} objectKey Server-controlled R2 object key.
 * @param {string} uploadId Active R2 multipart UploadId.
 * @param {Array<number>} partNumbers 1-based part numbers.
 * @param {number} [expiresInSeconds] Expiration in seconds.
 * @return {Promise<Array<{partNumber: number, url: string,
 *   expiresInSeconds: number}>>}
 */
async function createUploadPartUrls(
    objectKey,
    uploadId,
    partNumbers,
    expiresInSeconds,
) {
  const expiry = expiresInSeconds || DEFAULT_URL_EXPIRY_SECONDS;
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const bucket = getBucketName();

  const promises = partNumbers.map(async (partNumber) => {
    const command = new sdk.UploadPartCommand({
      Bucket: bucket,
      Key: objectKey,
      UploadId: uploadId,
      PartNumber: partNumber,
    });
    const url = await sdk.getSignedUrl(client, command, {expiresIn: expiry});
    return {
      partNumber: partNumber,
      url: url,
      expiresInSeconds: expiry,
    };
  });

  return Promise.all(promises);
}

/**
 * Completes an R2 multipart upload using verified part ETags.
 * @param {string} objectKey Server-controlled R2 object key.
 * @param {string} uploadId Active R2 multipart UploadId.
 * @param {Array<{partNumber: number, eTag: string}>} parts Completed parts.
 * @return {Promise<object>} CompleteMultipartUpload response.
 */
async function completeMultipartUpload(objectKey, uploadId, parts) {
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const formattedParts = parts.map((p) => ({
    PartNumber: p.partNumber,
    ETag: p.eTag,
  }));
  const command = new sdk.CompleteMultipartUploadCommand({
    Bucket: getBucketName(),
    Key: objectKey,
    UploadId: uploadId,
    MultipartUpload: {
      Parts: formattedParts,
    },
  });
  return client.send(command);
}

/**
 * Aborts an in-progress R2 multipart upload (idempotent if already gone).
 * @param {string} objectKey Server-controlled R2 object key.
 * @param {string} uploadId Active R2 multipart UploadId.
 * @return {Promise<void>}
 */
async function abortMultipartUpload(objectKey, uploadId) {
  if (!uploadId) return;
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const command = new sdk.AbortMultipartUploadCommand({
    Bucket: getBucketName(),
    Key: objectKey,
    UploadId: uploadId,
  });
  try {
    await client.send(command);
  } catch (err) {
    const code = (err && (err.name || err.Code)) || "";
    const status = err && err.$metadata && err.$metadata.httpStatusCode;
    if (code === "NoSuchUpload" || status === 404) {
      return;
    }
    throw err;
  }
}

/**
 * Verifies an R2 object exists and returns its content length and ETag.
 * @param {string} objectKey Server-controlled R2 object key.
 * @return {Promise<{exists: boolean, contentLength: number, eTag: string}>}
 */
async function headObject(objectKey) {
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const command = new sdk.HeadObjectCommand({
    Bucket: getBucketName(),
    Key: objectKey,
  });
  try {
    const res = await client.send(command);
    return {
      exists: true,
      contentLength: Number(res.ContentLength || 0),
      eTag: res.ETag || "",
    };
  } catch (err) {
    const code = (err && (err.name || err.Code)) || "";
    const status = err && err.$metadata && err.$metadata.httpStatusCode;
    if (code === "NotFound" || code === "NoSuchKey" || status === 404) {
      return {exists: false, contentLength: 0, eTag: ""};
    }
    throw err;
  }
}

/**
 * Generates a short-lived presigned GET URL for receiver download.
 * @param {string} objectKey Server-controlled R2 object key.
 * @param {number} [expiresInSeconds] Expiration in seconds.
 * @return {Promise<{url: string, expiresInSeconds: number}>}
 */
async function createDownloadUrl(objectKey, expiresInSeconds) {
  const expiry = expiresInSeconds || DEFAULT_URL_EXPIRY_SECONDS;
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const command = new sdk.GetObjectCommand({
    Bucket: getBucketName(),
    Key: objectKey,
  });
  const url = await sdk.getSignedUrl(client, command, {expiresIn: expiry});
  return {url: url, expiresInSeconds: expiry};
}

/**
 * Deletes an R2 object (idempotent if already deleted).
 * @param {string} objectKey Server-controlled R2 object key.
 * @return {Promise<void>}
 */
async function deleteObject(objectKey) {
  if (!objectKey) return;
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const command = new sdk.DeleteObjectCommand({
    Bucket: getBucketName(),
    Key: objectKey,
  });
  try {
    await client.send(command);
  } catch (err) {
    const code = (err && (err.name || err.Code)) || "";
    const status = err && err.$metadata && err.$metadata.httpStatusCode;
    if (code === "NoSuchKey" || code === "NotFound" || status === 404) {
      return;
    }
    throw err;
  }
}

/**
 * Batch-deletes multiple R2 objects in chunks of 1000 (idempotent).
 * @param {Array<string>} objectKeys Server-controlled R2 object keys.
 * @return {Promise<void>}
 */
async function deleteObjects(objectKeys) {
  if (!Array.isArray(objectKeys) || objectKeys.length === 0) return;
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const bucket = getBucketName();

  for (let i = 0; i < objectKeys.length; i += 1000) {
    const batch = objectKeys.slice(i, i + 1000).map((k) => ({Key: k}));
    const command = new sdk.DeleteObjectsCommand({
      Bucket: bucket,
      Delete: {
        Objects: batch,
        Quiet: true,
      },
    });
    try {
      await client.send(command);
    } catch (err) {
      const code = (err && (err.name || err.Code)) || "";
      const status = err && err.$metadata && err.$metadata.httpStatusCode;
      if (code === "NoSuchKey" || code === "NotFound" || status === 404) {
        continue;
      }
      throw err;
    }
  }
}

/**
 * Generates presigned PUT URLs for independent pipelined segment objects.
 * @param {Array<{segmentNumber: number, objectKey: string}>} items Segments.
 * @param {number} [expiresInSeconds] Expiration in seconds.
 * @return {Promise<Array<{segmentNumber: number, url: string,
 *   expiresInSeconds: number}>>}
 */
async function createSegmentPutUrls(items, expiresInSeconds) {
  const expiry = expiresInSeconds || DEFAULT_URL_EXPIRY_SECONDS;
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const bucket = getBucketName();

  const promises = items.map(async (item) => {
    const commandInput = {
      Bucket: bucket,
      Key: item.objectKey,
    };
    if (Number.isSafeInteger(item.contentLength) && item.contentLength > 0) {
      commandInput.ContentLength = item.contentLength;
    }
    const command = new sdk.PutObjectCommand(commandInput);
    const url = await sdk.getSignedUrl(client, command, {expiresIn: expiry});
    return {
      segmentNumber: item.segmentNumber,
      url: url,
      expiresInSeconds: expiry,
    };
  });
  return Promise.all(promises);
}

/**
 * Generates presigned GET URLs for independent pipelined segment objects.
 * @param {Array<{segmentNumber: number, objectKey: string}>} items Segments.
 * @param {number} [expiresInSeconds] Expiration in seconds.
 * @return {Promise<Array<{segmentNumber: number, url: string,
 *   expiresInSeconds: number}>>}
 */
async function createSegmentGetUrls(items, expiresInSeconds) {
  const expiry = expiresInSeconds || DEFAULT_URL_EXPIRY_SECONDS;
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const bucket = getBucketName();

  const promises = items.map(async (item) => {
    const command = new sdk.GetObjectCommand({
      Bucket: bucket,
      Key: item.objectKey,
    });
    const url = await sdk.getSignedUrl(client, command, {expiresIn: expiry});
    return {
      segmentNumber: item.segmentNumber,
      url: url,
      expiresInSeconds: expiry,
    };
  });
  return Promise.all(promises);
}

/**
 * Lists all objects under a server-controlled prefix (handling pagination).
 * Returns a Map of objectKey -> contentLength in bytes.
 * @param {string} prefix R2 object key prefix (e.g. "transfers/.../").
 * @return {Promise<Map<string, number>>} Map of key to byte size.
 */
async function listObjectsByPrefix(prefix) {
  const sdk = loadAwsSdk();
  const client = getS3Client();
  const bucket = getBucketName();
  const sizes = new Map();
  let continuationToken = undefined;

  do {
    const command = new sdk.ListObjectsV2Command({
      Bucket: bucket,
      Prefix: prefix,
      ContinuationToken: continuationToken,
    });
    const res = await client.send(command);
    const contents = Array.isArray(res.Contents) ? res.Contents : [];
    for (let i = 0; i < contents.length; i++) {
      const item = contents[i];
      if (item && item.Key) {
        sizes.set(item.Key, Number(item.Size || 0));
      }
    }
    continuationToken = res.IsTruncated ? res.NextContinuationToken : undefined;
  } while (continuationToken);

  return sizes;
}

module.exports = {
  R2_SECRETS,
  DEFAULT_URL_EXPIRY_SECONDS,
  createSinglePutUrl,
  createMultipartUpload,
  createUploadPartUrls,
  completeMultipartUpload,
  abortMultipartUpload,
  headObject,
  listObjectsByPrefix,
  createDownloadUrl,
  deleteObject,
  deleteObjects,
  createSegmentPutUrls,
  createSegmentGetUrls,
};
