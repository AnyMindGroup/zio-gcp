package com.anymindgroup.pubsub
package grpc

import zio.stream.ZStream
import zio.{RIO, Schedule, Scope}

import com.google.pubsub.v1.pubsub.ReceivedMessage as GReceivedMessage

private[grpc] type GrpcReceipt = (GReceivedMessage, AckReply)
private[grpc] type GrpcStream  = ZStream[Any, Throwable, GrpcReceipt]

def makeTopicPublisher[R, E](
  topicName: TopicName,
  serializer: Serializer[R, E],
  connection: PubsubConnectionConfig = PubsubConnectionConfig.Cloud,
): RIO[Scope, GrpcTopicPublisher[R, E]] =
  GrpcTopicPublisher.make(topicName = topicName, serializer = serializer, connection = connection)

def makeStreamingPullSubscriber(
  connection: PubsubConnectionConfig = PubsubConnectionConfig.Cloud,
  retrySchedule: Schedule[Any, Throwable, ?] = StreamingPullSubscriber.defaultRetrySchedule,
) = Subscriber.makeStreamingPullSubscriber(connection, retrySchedule)
