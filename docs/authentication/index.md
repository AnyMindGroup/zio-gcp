# Authentication

The module `zio-gcp-auth` provides methods for authentication.  
It's primarily meant to run on a VM in Google Cloud and make use of [compute metadata](https://cloud.google.com/compute/docs/metadata/overview).

Currently supported credentials and tokens:

| Credentials | [Access token](https://cloud.google.com/docs/authentication/token-types#access) | [ID token](https://cloud.google.com/docs/authentication/token-types#id) |
| --- | --- | --- |
| [Service account](https://cloud.google.com/docs/authentication#service-accounts) (via [compute metadata](https://cloud.google.com/compute/docs/metadata/overview)) | ✅ | ✅ |
| [User credentials](https://cloud.google.com/docs/authentication/application-default-credentials#personal) | ✅ | ❌ |
| [Impersonated service account](https://cloud.google.com/iam/docs/impersonating-service-accounts) | ✅ | ❌ |
| Service account (via private key) | ❌ | ❌ |

`zio-gcp-auth` intentionally excludes service account JSON keys to avoid handling long-lived private keys.
If `GOOGLE_APPLICATION_CREDENTIALS` points to a `service_account` key file, token acquisition fails.
Unset it before using one of these alternatives:

- On Google Cloud, attach a service account to the workload and use the metadata server.
- For local development, run `gcloud auth application-default login` for user credentials, or
  `gcloud auth application-default login --impersonate-service-account=SERVICE_ACCOUNT_EMAIL`
  to [impersonate a service account](https://cloud.google.com/docs/authentication/use-service-account-impersonation).

## Overriding the metadata server address

By default the compute metadata server is looked up at `metadata.google.internal`, which resolves
on a Google Cloud VM and nowhere else. Set `GCE_METADATA_HOST` to send those requests somewhere
else — a [metadata server emulator](https://github.com/salrashid123/gce_metadata_server) in a dev
container, a test double, or the `169.254.169.254` address when DNS is unavailable:

```sh
export GCE_METADATA_HOST=127.0.0.1:8080
```

The value is an authority — `host` or `host:port` — and takes no scheme. This is the same variable
Google's own client libraries read, so an environment already set up for one of those needs no
further configuration here.

With it set, `TokenProvider.defaultAccessTokenProvider` finds compute credentials off Google Cloud
exactly as it would on a VM, which means local runs need neither a service account key nor
`gcloud auth application-default login`.

## Limiting an access token to scopes

By default an access token can be used for everything the service account may do. Pass `scopes` to get
one that is limited to specific [OAuth scopes](https://developers.google.com/identity/protocols/oauth2/scopes),
for example a token that is only meant for logging in to a Cloud SQL database:

```scala
TokenProvider.defaultAccessTokenProvider(
  backend = backend,
  scopes = List("https://www.googleapis.com/auth/sqlservice.login"),
)
```

| Credentials | `scopes` |
| --- | --- |
| Service account via compute metadata, on GKE with Workload Identity | Applied by the metadata server |
| Service account via compute metadata, on a Compute Engine VM | Ignored without an error: the token has the scopes of the instance |
| Impersonated service account | Applied, instead of the scopes of the credentials |
| User credentials | Not supported: the token provider fails |

## Getting Started

To get started with sbt, add the dependency to your project in `build.sbt`
```scala
libraryDependencies ++= Seq(
  "com.anymindgroup" %% "zio-gcp-auth" % "@VERSION@"
)
```

## Token provider usage examples

<<< @/../examples/shared/src/main/scala/token_provider_examples.scala{scala}

