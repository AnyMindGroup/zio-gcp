package com.anymindgroup.gcp.auth

import java.time.Instant

import zio.*

import com.anymindgroup.gcp.ComputeMetadata
import com.anymindgroup.gcp.auth.Credentials.{
  ComputeServiceAccount,
  ImpersonatedServiceAccount,
  ServiceAccountKey,
  UserAccount,
}
import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import sttp.client4.*
import sttp.model.*

sealed abstract class TokenProviderException(cause: Throwable) extends Throwable(cause)
object TokenProviderException {
  final case class TokenRequestFailure(message: String)            extends TokenProviderException(new Throwable(message))
  case object CredentialsNotFound                                  extends TokenProviderException(new Throwable("Credentials not found"))
  final case class CredentialsFailure(cause: CredentialsException) extends TokenProviderException(cause)
  final case class Unexpected(cause: Throwable)                    extends TokenProviderException(cause)
}

trait TokenProvider[+T <: Token] {
  def token: UIO[TokenReceipt[T]]
}

object TokenProvider {
  // POST https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/PRIV_SA:generateIdToken
  val tokenBase: Uri = uri"https://oauth2.googleapis.com/token"

  object defaults {
    val refreshRetrySchedule: Schedule[Any, Any, Any] = Schedule.recurs(10)
    val refreshAtExpirationPercent: Double            = 0.9
  }

  private[auth] def responseToToken[T <: Token](
    res: Response[Either[Throwable, T]]
  ): IO[TokenProviderException, T] =
    res.body match {
      case Right(token) => ZIO.succeed(token)
      case Left(err)    => ZIO.fail(TokenProviderException.TokenRequestFailure(s"Failure on getting token: $err"))
    }

  private[auth] def userAccountTokenReq(creds: Credentials.UserAccount) =
    basicRequest
      .post(tokenBase)
      .body(
        s"""|{
            |  "grant_type": "refresh_token",
            |  "refresh_token": "${creds.refreshToken}",
            |  "client_id": "${creds.clientId}",
            |  "client_secret": "${creds.clientSecret.value.mkString}"
            |}""".stripMargin
      )
      .header(Header.contentType(MediaType.ApplicationJson), onDuplicate = DuplicateHeaderBehavior.Replace)
      .response(asStringAlways)
      .mapResponse(AccessToken.fromJsonString(_))

  private case class GenerateAccessTokenResponse(accessToken: String, expireTime: String)
  private object GenerateAccessTokenResponse:
    given JsonValueCodec[GenerateAccessTokenResponse] = JsonCodecMaker.make

    def fromString(json: String): Either[Throwable, AccessToken] =
      try
        val r          = readFromString[GenerateAccessTokenResponse](json)
        val expireTime = Instant.parse(r.expireTime)
        val now        = Instant.now()
        val expiresIn  = zio.Duration.fromSeconds(math.max(0L, expireTime.getEpochSecond - now.getEpochSecond))
        Right(AccessToken(r.accessToken, expiresIn))
      catch case e: Throwable => Left(e)

  private[auth] def generateAccessTokenReq(
    impersonationUrl: String,
    sourceToken: String,
    scopes: List[String],
    delegates: List[String],
  ): Request[Either[Throwable, AccessToken]] = {
    val scopeValues    = scopes.map(s => s""""$s"""").mkString(",")
    val delegateValues = delegates.map(d => s""""$d"""").mkString(",")
    basicRequest
      .post(uri"$impersonationUrl")
      .header("Authorization", s"Bearer $sourceToken")
      .body(s"""{"scope": [$scopeValues], "delegates": [$delegateValues]}""")
      .header(Header.contentType(MediaType.ApplicationJson), onDuplicate = DuplicateHeaderBehavior.Replace)
      .response(asStringAlways)
      .mapResponse(GenerateAccessTokenResponse.fromString(_))
  }

  private def autoRefreshTokenProvider[T <: Token](
    requestToken: IO[TokenProviderException, TokenReceipt[T]],
    refreshRetrySchedule: Schedule[Any, Any, Any],
    refreshAtExpirationPercent: Double,
  ): ZIO[Scope, TokenProviderException, TokenProvider[T]] = {
    def refreshTokenJob(ref: Ref[TokenReceipt[T]]) =
      (for
        current   <- ref.get
        _         <- ZIO.sleep(current.token.expiresInOfPercent(refreshAtExpirationPercent))
        refreshed <- requestToken.retry(refreshRetrySchedule)
        _         <- ref.update(_ => refreshed)
      yield ()).repeat[Any, Long](Schedule.forever)

    for
      token <- requestToken
      ref   <- zio.Ref.make(token)
      _     <- refreshTokenJob(ref).forkScoped
    yield new TokenProvider[T] {
      override def token: UIO[TokenReceipt[T]] = ref.get
    }
  }

  private[auth] def autoRefreshTokenProviderByRequest[T <: Token](
    backend: GenericBackend[Task, Any],
    req: Request[Either[Throwable, T]],
    refreshRetrySchedule: Schedule[Any, Any, Any],
    refreshAtExpirationPercent: Double,
  ): ZIO[Scope, TokenProviderException, TokenProvider[T]] = {
    def requestToken: IO[TokenProviderException, TokenReceipt[T]] = for
      _     <- ZIO.log("Requesting new access token...")
      token <- backend
                 .send(req)
                 .mapError(e => TokenProviderException.Unexpected(e))
                 .flatMap(responseToToken)
      now <- Clock.instant
      _   <- ZIO.log(s"Retrieved new token with expiry in ${token.expiresIn.getSeconds()}s")
    yield TokenReceipt(token, now)

    autoRefreshTokenProvider(requestToken, refreshRetrySchedule, refreshAtExpirationPercent)
  }

  def defaultAccessTokenProvider(
    backend: GenericBackend[Task, Any],
    lookupComputeMetadataFirst: Boolean = false,
    refreshRetrySchedule: Schedule[Any, Any, Any] = TokenProvider.defaults.refreshRetrySchedule,
    refreshAtExpirationPercent: Double = TokenProvider.defaults.refreshAtExpirationPercent,
    scopes: List[String] = List.empty,
  ): ZIO[Scope, TokenProviderException, TokenProvider[AccessToken]] =
    Credentials
      .auto(backend, lookupComputeMetadataFirst)
      .mapError(e => TokenProviderException.CredentialsFailure(e))
      .flatMap {
        case None              => ZIO.fail(TokenProviderException.CredentialsNotFound)
        case Some(credentials) =>
          accessTokenProvider(credentials, backend, refreshRetrySchedule, refreshAtExpirationPercent, scopes)
      }

  def defaultIdTokenProvider(
    audience: String,
    backend: GenericBackend[Task, Any],
    lookupComputeMetadataFirst: Boolean = false,
    refreshRetrySchedule: Schedule[Any, Any, Any] = TokenProvider.defaults.refreshRetrySchedule,
    refreshAtExpirationPercent: Double = TokenProvider.defaults.refreshAtExpirationPercent,
  ): ZIO[Scope, TokenProviderException, TokenProvider[IdToken]] =
    Credentials
      .auto(backend, lookupComputeMetadataFirst)
      .mapError(e => TokenProviderException.CredentialsFailure(e))
      .flatMap {
        case None              => ZIO.fail(TokenProviderException.CredentialsNotFound)
        case Some(credentials) =>
          idTokenProvider(audience, credentials, backend, refreshRetrySchedule, refreshAtExpirationPercent)
      }

  def idTokenProvider(
    audience: String,
    credentials: Credentials,
    backend: GenericBackend[Task, Any],
    refreshRetrySchedule: Schedule[Any, Any, Any] = TokenProvider.defaults.refreshRetrySchedule,
    refreshAtExpirationPercent: Double = TokenProvider.defaults.refreshAtExpirationPercent,
  ): ZIO[Scope, TokenProviderException, TokenProvider[IdToken]] =
    credentials match {
      case ComputeServiceAccount(_) =>
        autoRefreshTokenProviderByRequest(
          backend,
          ComputeMetadata.serviceAccountIdTokenReq(audience),
          refreshRetrySchedule,
          refreshAtExpirationPercent,
        )
      case _: UserAccount =>
        ZIO.fail(
          TokenProviderException.CredentialsFailure(
            CredentialsException.InvalidCredentialsFile(
              s"Getting ID token by user account credentials is not supported."
            )
          )
        )
      // Service account key credentials might be supported later
      case ServiceAccountKey(email, _) =>
        ZIO.fail(
          TokenProviderException.CredentialsFailure(
            CredentialsException.InvalidCredentialsFile(
              s"Got credentials for service account $email. Service account key credentials are not supported."
            )
          )
        )
      case _: ImpersonatedServiceAccount =>
        ZIO.fail(
          TokenProviderException.CredentialsFailure(
            CredentialsException.InvalidCredentialsFile(
              s"Getting ID token by impersonated service account credentials is not supported."
            )
          )
        )
    }

  /**
   * @param scopes
   *   limits the access token to these OAuth scopes, the credentials' default
   *   scopes if empty. They replace the scopes of impersonated service account
   *   credentials. User account credentials fail if any are given. See
   *   [[ComputeMetadata.serviceAccountAccessTokenReq]] for compute credentials.
   */
  def accessTokenProvider(
    credentials: Credentials,
    backend: GenericBackend[Task, Any],
    refreshRetrySchedule: Schedule[Any, Any, Any] = TokenProvider.defaults.refreshRetrySchedule,
    refreshAtExpirationPercent: Double = TokenProvider.defaults.refreshAtExpirationPercent,
    scopes: List[String] = List.empty,
  ): ZIO[Scope, TokenProviderException, TokenProvider[AccessToken]] =
    credentials match {
      case ComputeServiceAccount(_) =>
        autoRefreshTokenProviderByRequest(
          backend,
          ComputeMetadata.serviceAccountAccessTokenReq(scopes),
          refreshRetrySchedule,
          refreshAtExpirationPercent,
        )
      case _: UserAccount if scopes.nonEmpty =>
        ZIO.fail(
          TokenProviderException.CredentialsFailure(
            CredentialsException.InvalidCredentialsFile(
              "Requesting scopes by user account credentials is not supported."
            )
          )
        )
      case user: UserAccount =>
        autoRefreshTokenProviderByRequest(
          backend,
          userAccountTokenReq(user),
          refreshRetrySchedule,
          refreshAtExpirationPercent,
        )
      // Service account key credentials might be supported later
      case ServiceAccountKey(email, _) =>
        ZIO.fail(
          TokenProviderException.CredentialsFailure(
            CredentialsException.InvalidCredentialsFile(
              s"Got credentials for service account $email. Service account key credentials are not supported."
            )
          )
        )
      case impersonated: ImpersonatedServiceAccount =>
        for
          sourceProvider <- accessTokenProvider(
                              impersonated.sourceCredentials,
                              backend,
                              refreshRetrySchedule,
                              refreshAtExpirationPercent,
                            )
          provider <- autoRefreshTokenProvider(
                        requestToken = for
                          sourceReceipt <- sourceProvider.token
                          _             <- ZIO.log("Requesting new impersonated access token...")
                          token         <- backend
                                     .send(
                                       generateAccessTokenReq(
                                         impersonated.serviceAccountImpersonationUrl,
                                         sourceReceipt.token.token,
                                         if scopes.isEmpty then impersonated.scopes else scopes,
                                         impersonated.delegates,
                                       )
                                     )
                                     .mapError(e => TokenProviderException.Unexpected(e))
                                     .flatMap(responseToToken)
                          now <- Clock.instant
                          _   <-
                            ZIO.log(s"Retrieved new impersonated token with expiry in ${token.expiresIn.getSeconds()}s")
                        yield TokenReceipt(token, now),
                        refreshRetrySchedule = refreshRetrySchedule,
                        refreshAtExpirationPercent = refreshAtExpirationPercent,
                      )
        yield provider
    }

  def noTokenProvider: TokenProvider[Token] = new TokenProvider[Token] {
    override def token: UIO[TokenReceipt[Token]] = Clock.instant.map(TokenReceipt(Token.noop, _))
  }

  def defaultAccessTokenProviderLayer(
    lookupComputeMetadataFirst: Boolean = false,
    refreshRetrySchedule: Schedule[Any, Any, Any] = TokenProvider.defaults.refreshRetrySchedule,
    refreshAtExpirationPercent: Double = TokenProvider.defaults.refreshAtExpirationPercent,
    scopes: List[String] = List.empty,
  ): ZLayer[GenericBackend[Task, Any], TokenProviderException, TokenProvider[AccessToken]] =
    ZLayer.scoped(
      ZIO.serviceWithZIO[GenericBackend[Task, Any]](backend =>
        defaultAccessTokenProvider(
          backend = backend,
          lookupComputeMetadataFirst = lookupComputeMetadataFirst,
          refreshRetrySchedule = refreshRetrySchedule,
          refreshAtExpirationPercent = refreshAtExpirationPercent,
          scopes = scopes,
        )
      )
    )

  def defaultIdTokenProviderLayer(
    audience: String,
    lookupComputeMetadataFirst: Boolean = false,
    refreshRetrySchedule: Schedule[Any, Any, Any] = TokenProvider.defaults.refreshRetrySchedule,
    refreshAtExpirationPercent: Double = TokenProvider.defaults.refreshAtExpirationPercent,
  ): ZLayer[GenericBackend[Task, Any], TokenProviderException, TokenProvider[IdToken]] =
    ZLayer.scoped(
      ZIO.serviceWithZIO[GenericBackend[Task, Any]](backend =>
        defaultIdTokenProvider(
          audience = audience,
          backend = backend,
          lookupComputeMetadataFirst = lookupComputeMetadataFirst,
          refreshRetrySchedule = refreshRetrySchedule,
          refreshAtExpirationPercent = refreshAtExpirationPercent,
        )
      )
    )
}
