package com.anymindgroup.pubsub.grpc

import java.io.{ByteArrayInputStream, InputStream}

import com.google.pubsub.v1.pubsub.*
import io.grpc.MethodDescriptor
import scalapb.{GeneratedMessage, GeneratedMessageCompanion}

private[grpc] object Methods:
  private def marshaller[A <: GeneratedMessage](companion: GeneratedMessageCompanion[A]) =
    new MethodDescriptor.Marshaller[A]:
      def stream(value: A): InputStream = new ByteArrayInputStream(value.toByteArray)
      def parse(stream: InputStream): A = companion.parseFrom(stream)

  private def method[A <: GeneratedMessage, B <: GeneratedMessage](
    service: String,
    name: String,
    request: GeneratedMessageCompanion[A],
    response: GeneratedMessageCompanion[B],
  ) =
    val descriptor = PubsubProto.javaDescriptor.findServiceByName(service).findMethodByName(name)
    val kind       = if descriptor.isClientStreaming && descriptor.isServerStreaming then
      MethodDescriptor.MethodType.BIDI_STREAMING
    else MethodDescriptor.MethodType.UNARY
    MethodDescriptor
      .newBuilder(marshaller(request), marshaller(response))
      .setFullMethodName(MethodDescriptor.generateFullMethodName(descriptor.getService.getFullName, name))
      .setType(kind)
      .build()

  val publish         = method("Publisher", "Publish", PublishRequest, PublishResponse)
  val getSubscription = method("Subscriber", "GetSubscription", GetSubscriptionRequest, Subscription)
  val streamingPull   = method("Subscriber", "StreamingPull", StreamingPullRequest, StreamingPullResponse)
