package com.anymindgroup.pubsub
package grpc

import java.time.Instant

import zio.stream.ZStream
import zio.{Chunk, RIO, Schedule, Scope}

import com.anymindgroup.pubsub.grpc.internal.GrpcClient
import com.google.pubsub.v1.pubsub.ReceivedMessage as GReceivedMessage

object Subscriber {
  type StreamAckDeadlineSeconds = Int

  def makeStreamingPullSubscriber(
    connection: PubsubConnectionConfig,
    retrySchedule: Schedule[Any, Throwable, ?] = StreamingPullSubscriber.defaultRetrySchedule,
  ): RIO[Scope, Subscriber] =
    GrpcClient.make(connection).map { client =>
      new Subscriber {
        override def subscribeRaw(subscriptionName: SubscriptionName): ZStream[Any, Throwable, RawReceipt] =
          ZStream.unwrapScoped(StreamingPullSubscriber.makeRawStream(subscriptionName, retrySchedule, client)).map {
            case (message, reply) => (toRawReceivedMessage(message), reply)
          }
      }
    }

  private[pubsub] def toRawReceivedMessage(rm: GReceivedMessage): ReceivedMessage.Raw = {
    val msg = rm.getMessage
    val ts  = msg.getPublishTime

    ReceivedMessage(
      data = Chunk.fromArray(msg.data.toByteArray()),
      meta = ReceivedMessage.Metadata(
        messageId = MessageId(msg.messageId),
        ackId = AckId(rm.ackId),
        orderingKey = OrderingKey.fromString(msg.orderingKey),
        publishTime = Instant
          .ofEpochSecond(ts.seconds)
          .plusNanos(ts.nanos.toLong),
        attributes = msg.attributes,
        deliveryAttempt = rm.deliveryAttempt,
      ),
    )
  }

}
