package com.anymindgroup.pubsub
package grpc

import zio.{Chunk, NonEmptyChunk, RIO, Scope, ZIO}

import com.google.protobuf.ByteString
import com.google.pubsub.v1.pubsub.{PublishRequest, PubsubMessage}
import internal.GrpcClient

class GrpcTopicPublisher[R, E] private[pubsub] (
  publisher: GrpcClient,
  topicName: TopicName,
  serde: Serializer[R, E],
) extends Publisher[R, E] {
  override def publish(messages: NonEmptyChunk[PublishMessage[E]]): RIO[R, NonEmptyChunk[MessageId]] =
    for
      batch <- ZIO.foreach(messages) { event =>
                 serde
                   .serialize(event.data)
                   .map(bytes =>
                     PubsubMessage(
                       data = ByteString.copyFrom(bytes.toArray),
                       attributes = event.attributes,
                       orderingKey = event.orderingKey.fold("")(_.value),
                     )
                   )
               }
      response <- publisher.unary(Methods.publish, PublishRequest(topicName.fullName, batch.toChunk))
      ids      <- ZIO
               .fromOption(NonEmptyChunk.fromChunk(Chunk.fromIterable(response.messageIds).map(MessageId(_))))
               .orElseFail(new IllegalStateException("Publish returned no message IDs"))
    yield ids

  override def publish(event: PublishMessage[E]): ZIO[R, Throwable, MessageId] =
    publish(NonEmptyChunk(event)).map(_.head)
}

object GrpcTopicPublisher:
  def make[R, E](
    topicName: TopicName,
    serializer: Serializer[R, E],
    connection: PubsubConnectionConfig,
  ): RIO[Scope, GrpcTopicPublisher[R, E]] =
    GrpcClient.make(connection).map(GrpcTopicPublisher(_, topicName, serializer))
