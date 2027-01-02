package com.anymindgroup.pubsub.grpc

import java.time.Instant

import zio.Scope
import zio.test.*
import zio.test.Assertion.*

import com.anymindgroup.pubsub.*
import com.anymindgroup.pubsub.grpc.Subscriber as GSubscriber
import com.google.protobuf.timestamp.Timestamp
import com.google.pubsub.v1.pubsub.{PubsubMessage, ReceivedMessage as GReceivedMessage}

object SubscriberSpec extends ZIOSpecDefault {

  val receivedMessageGen: Gen[Any, GReceivedMessage] = for
    ackId           <- Gen.uuid.map(_.toString())
    messageId       <- Gen.alphaNumericStringBounded(1, 20)
    deliveryAttempt <- Gen.int(0, Int.MaxValue)
    orderingKey     <- Gen.option(Gen.alphaNumericString)
    attrs           <- Gen.mapOfBounded(0, 20)(Gen.alphaNumericString, Gen.alphaNumericString)
    ts              <- Gen.long(0L, Int.MaxValue.toLong).map(Instant.ofEpochSecond)
  yield GReceivedMessage(
    ackId = ackId,
    deliveryAttempt = deliveryAttempt,
    message = Some(
      PubsubMessage(
        attributes = attrs,
        publishTime = Some(Timestamp(ts.getEpochSecond, ts.getNano)),
        messageId = messageId,
        orderingKey = orderingKey.getOrElse(""),
      )
    ),
  )

  override def spec: Spec[TestEnvironment & Scope, Any] = suite("SubscriberSpec")(
    test("get meta data from ReceivedMessage") {
      check(receivedMessageGen) { sample =>
        val res = GSubscriber.toRawReceivedMessage(sample)
        for
          _ <- assertTrue(res.meta.ackId == AckId(sample.ackId))
          _ <- assertTrue(res.meta.messageId == MessageId(sample.getMessage.messageId))
          _ <- assertTrue(
                 res.meta.orderingKey == OrderingKey.fromString(sample.getMessage.orderingKey)
               )
          _ <- assert(res.meta.attributes)(hasSameElements(sample.getMessage.attributes))
          _ <- assertTrue(res.meta.publishTime.getEpochSecond == sample.getMessage.getPublishTime.seconds)
          _ <- assertTrue(res.meta.publishTime.getNano == sample.getMessage.getPublishTime.nanos)
          _ <- assertTrue(res.meta.deliveryAttempt == sample.deliveryAttempt)
          _ <- assertTrue(res.data.length == sample.getMessage.data.size())
        yield assertCompletes
      }
    }
  )
}
