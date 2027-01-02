import zio.ZIO.logInfo
import zio.{ZIO, ZLayer}

import com.anymindgroup.gcp.auth.AuthedBackend
import com.anymindgroup.gcp.pubsub.v1.*
import com.anymindgroup.pubsub.*
import com.anymindgroup.pubsub.grpc.{makeStreamingPullSubscriber, makeTopicPublisher}
import com.anymindgroup.pubsub.http.{AuthConfig, makeAuthedBackend}
import sttp.client4.ResponseException.UnexpectedStatusCode

object ZIOPubsubTestGrpc extends ZIOPubsubTestApp with ZIOPubsubTestRuntime:

  private def pubLayer = ZLayer.scoped:
    for
      c         <- ZIO.service[PubsubConnectionConfig]
      topicName <- ZIO.service[TopicName]
      p         <- makeTopicPublisher(
             topicName = topicName,
             serializer = Serde.utf8String,
             connection = c,
           )
    yield p

  private def subLayer = ZLayer.scoped:
    for
      c <- ZIO.service[PubsubConnectionConfig]
      s <- makeStreamingPullSubscriber(connection = c)
    yield s

  private def backendLayer =
    ZLayer.scoped:
      for
        connection <- ZIO.service[PubsubConnectionConfig]
        backend    <- makeAuthedBackend(connection, AuthConfig.default.copy(lookupComputeMetadataFirst = false))
      yield backend

  def testBootstrap =
    (backendLayer >+>
      ZLayer.fromZIO {
        for
          backend <- ZIO.service[AuthedBackend]
          topic   <- ZIO.service[TopicName]
          sub     <- ZIO.service[SubscriptionName]
          _       <- logInfo(s"⏳ Creating topic ${topic.fullName}...")
          _       <- resources.projects.Topics
                 .create(
                   projectsId = topic.projectId,
                   topicsId = topic.topic,
                   request = schemas.Topic(name = topic.fullName),
                 )
                 .send(backend)
                 .map(_.body)
                 .flatMap:
                   case Right(t)                                               => logInfo(s"✅ Topic ${t.name} created")
                   case Left(UnexpectedStatusCode(_, r)) if r.code.code == 409 =>
                     logInfo(s"✅ Topic ${topic.fullName} exists")
                   case Left(err) => ZIO.fail(err)
          _ <- logInfo(s"⏳ Creating subscription ${sub.fullName}...")
          _ <- resources.projects.Subscriptions
                 .create(
                   projectsId = sub.projectId,
                   subscriptionsId = sub.subscription,
                   request = schemas.Subscription(
                     name = sub.fullName,
                     topic = topic.fullName,
                   ),
                 )
                 .send(backend)
                 .map(_.body)
                 .flatMap:
                   case Left(UnexpectedStatusCode(_, r)) if r.code.code == 409 =>
                     logInfo(s"✅ Subscription ${sub.fullName} exists")
                   case Left(err) => ZIO.fail(err)
                   case Right(s)  => logInfo(s"✅ Subscription ${s.name} created")
        yield ()
      }) >>> (pubLayer ++ subLayer)
