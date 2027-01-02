# Admin

Use `zio-pubsub-http` to manage topics and subscriptions, including when you publish and consume messages with `zio-pubsub-grpc`.

This example creates a topic and subscription on the local emulator. For Google Cloud, use `PubsubConnectionConfig.Cloud` and replace the project ID.

```scala
import zio.*

import com.anymindgroup.gcp.pubsub.v1.{resources, schemas}
import com.anymindgroup.pubsub.{PubsubConnectionConfig, SubscriptionName, TopicName}
import com.anymindgroup.pubsub.http.{AuthConfig, makeAuthedBackend}

object ExamplesAdminSetup extends ZIOAppDefault:
  val topic = TopicName("any", "example-topic")
  val sub = SubscriptionName("any", "example-subscription")

  def run =
    for
      backend <- makeAuthedBackend(
                   PubsubConnectionConfig.Emulator("localhost", 8085),
                   // Match the gRPC client's credential lookup order on Google Cloud.
                   AuthConfig.default.copy(lookupComputeMetadataFirst = false),
                 )
      _ <- resources.projects.Topics
             .create(
               projectsId = topic.projectId,
               topicsId = topic.topic,
               request = schemas.Topic(name = topic.fullName),
             )
             .send(backend)
             .flatMap(r => ZIO.fromEither(r.body))
      _ <- resources.projects.Subscriptions
             .create(
               projectsId = sub.projectId,
               subscriptionsId = sub.subscription,
               request = schemas.Subscription(name = sub.fullName, topic = topic.fullName),
             )
             .send(backend)
             .flatMap(r => ZIO.fromEither(r.body))
    yield ()
```
