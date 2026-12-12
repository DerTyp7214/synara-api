# Image Cache

The image cache gives a cover that only exists on a Synara server a public URL. Clients use it for Discord Rich Presence, which can only show an image it can load from the internet. It is not used for shared links.

The image cache host is a separate service and is not part of this repository. This page describes what the Synara server expects of it, as implemented in `services/metadata/ImageCacheService.kt`.

## Configuration

| Setting | Where | Description |
|---|---|---|
| `IMAGE_CACHE_URL` | environment (`imageCache.url`) | Base URL of the image cache host. Empty disables the image cache. |
| `IMAGE_CACHE_TOKEN` | environment (`imageCache.token`) | Bearer token the server sends when it uploads an image. |
| `imagecache.token` | credential name | The same token, stored through the credential settings page or handed out by a [credential server](CREDENTIAL_SERVER.md). |

The URL is read from the configuration only (`ImageCacheConfig` in `config/ServerConfig.kt`). The token is resolved through the credential provider (`LocalCredentialStore`): a token stored through the admin settings wins over `IMAGE_CACHE_TOKEN`, and a server connected to a credential server receives the token granted as `imagecache.token`.

The provider counts as available as soon as `IMAGE_CACHE_URL` is not blank. The token is checked only when a URL is requested.

## Contract with the image cache host

For every request the server builds one URL: `IMAGE_CACHE_URL` with the image's content hash appended as a further path segment. The hash is the one the server stores for the image (column `hash` of the `image` table, the lowercase hex SHA-256 of the image bytes), so the same cover always maps to the same URL.

```
<IMAGE_CACHE_URL>/<imageHash>
```

The host has to support two methods on that URL:

1. **`HEAD <url>`**, sent without any authentication. The server only looks at the status code.
   - `404` means the image is not cached yet, and the server uploads it (step 2).
   - Any other status counts as "nothing to upload". The server only logs the status.
2. **`PUT <url>`** with `Authorization: Bearer <token>` and the raw bytes of the stored image file as the body. The server sends the original file, not a thumbnail. It does not set an image content type, so the host has to tell the format from the bytes, not from the `Content-Type` header. A non-2xx answer is logged with its body and is not retried.

In every case except a missing image or a missing token, the server returns the URL from step 1 to the client, also when the `HEAD` answered with an error or the upload failed. The server does not check that the URL can be loaded afterwards.

`GET <url>` is never called by the server. It is called by whoever displays the image (for Discord Rich Presence, Discord), so the host has to serve the uploaded bytes at that URL publicly, without authentication.

The server uses its shared HTTP client for both requests (`HttpClientFactory.api`: 30 s connect and socket timeout, 1 min request timeout). A network error on the `HEAD` or `PUT` is not caught by `ImageCacheService` and reaches the caller as an error.

## Asking for a URL

Clients ask through the metadata service with the `imageCache` provider:

| Transport | Call |
|---|---|
| RPC | `IMetadataService.getImageUrlByImageId(MetadataType.imageCache, imageId)` |
| REST | `GET /metadata/imageCache/imageUrlByImageId/{imageId}` (JWT) |

`imageId` is the id of a server image, for example a song's or album's cover id. The result is the public URL as a string, or `null` when:

- `IMAGE_CACHE_URL` is unset or blank, or
- no image with that id exists, or
- no token is configured.

Check first whether the server has an image cache. `getSupportedFeatures(MetadataType.imageCache)` (REST `GET /metadata/imageCache/supportedFeatures`) contains `GET_IMAGE_URL_BY_IMAGE_ID` only while `IMAGE_CACHE_URL` is set, and returns an empty set otherwise. Do not call `getImageUrlByImageId` with `imageCache` while that feature is missing.

A call made anyway while `IMAGE_CACHE_URL` is unset returns `null` without contacting any host. `MetadataDispatcherService` passes the call on without checking `supported()`, so `ImageCacheService` checks it itself. `application.yaml` defines the URL as `${IMAGE_CACHE_URL:}`, so an unset variable is read as an empty string, which counts as unset.

Each call can cause a `HEAD` and a `PUT` to the image cache host, so cache the returned URL per image in the client instead of asking on every track change.
