package com.anymindgroup.pubsub.grpc

import zio.Scope
import zio.test.*

import com.anymindgroup.pubsub.Serde

object GrpcPubsubSpec extends ZIOSpecDefault {
  override def spec: Spec[Scope, Any] = suite("GrpcPubsubSpec")(
    com.anymindgroup.pubsub.PubsubIntegrationSpec.spec(
      publisherImpl = (connection, topic) =>
        makeTopicPublisher(
          topicName = topic,
          serializer = Serde.utf8String,
          connection = connection,
        ),
      subscriberImpl = connection => makeStreamingPullSubscriber(connection = connection),
    )
  )
}
