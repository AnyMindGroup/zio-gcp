package com.anymindgroup.pubsub.grpc

import zio.*
import zio.test.*

import com.anymindgroup.gcp.auth.{Credentials, TokenProvider}
import com.anymindgroup.pubsub.grpc.internal.GrpcClient
import com.google.pubsub.v1.pubsub.{
  GetSubscriptionRequest,
  PublishRequest,
  PublishResponse,
  StreamingPullRequest,
  StreamingPullResponse,
  Subscription,
}
import io.grpc.{CallOptions, Channel, ClientCall, Metadata, MethodDescriptor, Status}
import sttp.client4.impl.zio.RIOMonadAsyncError
import sttp.client4.testing.{BackendStub, ResponseStub}
import sttp.model.StatusCode

object GrpcClientSpec extends ZIOSpecDefault:
  private class Call[A, B] extends ClientCall[A, B]:
    @volatile var listener: ClientCall.Listener[B] = scala.compiletime.uninitialized
    @volatile var requested                        = 0
    @volatile var cancelled                        = false
    @volatile var ready                            = false
    @volatile var sent                             = Vector.empty[A]

    override def isReady(): Boolean                               = ready
    def start(l: ClientCall.Listener[B], headers: Metadata): Unit = listener = l
    def request(n: Int): Unit                                     = requested += n
    def sendMessage(value: A): Unit                               = sent = sent :+ value
    def halfClose(): Unit                                         = ()
    def cancel(reason: String, cause: Throwable): Unit            = cancelled = true

    def client = new GrpcClient(
      new Channel {
        def authority(): String                                                                   = "test"
        def newCall[X, Y](method: MethodDescriptor[X, Y], options: CallOptions): ClientCall[X, Y] =
          Call.this.asInstanceOf[ClientCall[X, Y]]
      },
      ZIO.succeed(new Metadata()),
    )

  private def unary(call: Call[PublishRequest, PublishResponse]) =
    call.client
      .unary(Methods.publish, PublishRequest())
      .fork
      .tap(_ => ZIO.yieldNow.repeatUntil(_ => call.sent.nonEmpty))

  private def scriptedUnary[A, B](method: MethodDescriptor[A, B], request: A, response: B, statuses: Status*) =
    val calls   = new java.util.concurrent.ConcurrentLinkedQueue[CallOptions]()
    val channel = new Channel:
      def authority(): String                                                                       = "test"
      def newCall[X, Y](descriptor: MethodDescriptor[X, Y], options: CallOptions): ClientCall[X, Y] =
        val status = statuses.lift(calls.size()).getOrElse(Status.OK)
        val _      = calls.add(options)
        new Call[X, Y]:
          override def halfClose(): Unit =
            if status.isOk then listener.onMessage(response.asInstanceOf[Y])
            listener.onClose(status, new Metadata())
    for
      fiber  <- new GrpcClient(channel, ZIO.succeed(new Metadata())).unary(method, request).either.fork
      _      <- TestClock.adjust(10.seconds)
      result <- fiber.join
    yield (result, calls.toArray(Array.empty[CallOptions]).map(_.getDeadline).toList)

  def spec = suite("grpc-java client")(
    test("GetSubscription retries transient failures with fresh calls sharing one deadline") {
      val expected = Subscription(ackDeadlineSeconds = 20)
      scriptedUnary(Methods.getSubscription, GetSubscriptionRequest(), expected, Status.UNAVAILABLE).map {
        case (result, deadlines) =>
          assertTrue(result == Right(expected), deadlines.size == 2, deadlines.distinct.size == 1)
      }
    },
    test("only Publish retries resource exhaustion") {
      val expected = PublishResponse(Seq("id"))
      for
        (published, pubCalls) <- scriptedUnary(Methods.publish, PublishRequest(), expected, Status.RESOURCE_EXHAUSTED)
        (lookup, subCalls)    <-
          scriptedUnary(Methods.getSubscription, GetSubscriptionRequest(), Subscription(), Status.RESOURCE_EXHAUSTED)
      yield assertTrue(published == Right(expected), pubCalls.size == 2, lookup.isLeft, subCalls.size == 1)
    },
    test("Publish stops after five retries and returns the last status") {
      scriptedUnary(
        Methods.publish,
        PublishRequest(),
        PublishResponse(),
        (List.fill(5)(Status.UNAVAILABLE) :+ Status.ABORTED)*
      ).map { case (result, calls) =>
        assertTrue(result.left.exists(_.getStatus.getCode == Status.Code.ABORTED), calls.size == 6)
      }
    },
    test("token refresh retries with a delay and recovers after more than ten failures") {
      for
        requests <- Ref.make(0)
        backend   = BackendStub[Task](new RIOMonadAsyncError[Any]).whenAnyRequest.thenRespondF { _ =>
                    requests.updateAndGet(_ + 1).map {
                      case n if n > 1 && n <= 13 => ResponseStub.adjust("", StatusCode.ServiceUnavailable)
                      case n                     =>
                        ResponseStub.adjust(
                          s"""{"access_token":"token-$n","expires_in":100,"token_type":"Bearer"}""",
                          StatusCode.Ok,
                        )
                    }
                  }
        provider <- TokenProvider.accessTokenProvider(
                      Credentials.ComputeServiceAccount(""),
                      backend,
                      refreshRetrySchedule = GrpcClient.refreshRetrySchedule,
                    )
        _         <- TestClock.adjust(91.seconds)
        attempts  <- requests.get
        _         <- TestClock.adjust(120.seconds)
        refreshed <- provider.token
      yield assertTrue(attempts == 2, refreshed.token.token == "token-14")
    },
    test("unary completion returns the response") {
      val call     = new Call[PublishRequest, PublishResponse]
      val expected = PublishResponse(Seq("id"))
      for
        fiber  <- unary(call)
        _       = call.listener.onMessage(expected)
        _       = call.listener.onClose(Status.OK, new Metadata())
        result <- fiber.join
      yield assertTrue(result == expected, call.requested == 1)
    },
    test("an empty unary response fails") {
      val call = new Call[PublishRequest, PublishResponse]
      for
        fiber <- unary(call)
        _      = call.listener.onClose(Status.OK, new Metadata())
        error <- fiber.join.flip
      yield assertTrue(error.getStatus.getCode == Status.Code.INTERNAL)
    },
    test("interrupting a unary call cancels it") {
      val call = new Call[PublishRequest, PublishResponse]
      for
        fiber <- unary(call)
        _     <- fiber.interrupt
      yield assertTrue(call.cancelled)
    },
    test("streaming replenishes demand, observes readiness and releases the call") {
      val call    = new Call[StreamingPullRequest, StreamingPullResponse]
      val initial = StreamingPullRequest(subscription = "test")
      for result <- ZIO.scoped {
                      for
                        stream       <- call.client.bidi(Methods.streamingPull, initial)
                        initialDemand = call.requested
                        sender       <- stream.awaitReady.fork
                        _             = call.ready = true
                        _             = call.listener.onReady()
                        _            <- sender.join
                        _             = call.listener.onMessage(StreamingPullResponse())
                        _             = call.listener.onClose(Status.OK, new Metadata())
                        responses    <- stream.responses.runCollect
                      yield assertTrue(
                        initialDemand == 16,
                        call.requested == 17,
                        responses.size == 1,
                        call.sent == Vector(initial),
                      )
                    }
      yield result && assertTrue(call.cancelled)
    },
    test("interrupting a pull cancels a call even when the peer never closes") {
      val call = new Call[StreamingPullRequest, StreamingPullResponse]
      for
        started <- Promise.make[Nothing, Unit]
        fiber   <- ZIO.scoped {
                   for
                     stream <- call.client.bidi(Methods.streamingPull, StreamingPullRequest())
                     _      <- started.succeed(())
                     _      <- stream.responses.runDrain
                   yield ()
                 }.fork
        _ <- started.await
        _ <- fiber.interrupt
      yield assertTrue(call.cancelled)
    } @@ TestAspect.withLiveClock,
    test("remote failure wakes blocked senders and preserves trailers") {
      val call     = new Call[StreamingPullRequest, StreamingPullResponse]
      val trailers = new Metadata()
      ZIO.scoped {
        for
          stream    <- call.client.bidi(Methods.streamingPull, StreamingPullRequest())
          sender    <- stream.awaitReady.fork
          _          = call.listener.onClose(Status.UNAVAILABLE, trailers)
          error     <- stream.responses.runDrain.flip
          sendError <- sender.join.flip
        yield assertTrue(
          Status.fromThrowable(error).getCode == Status.Code.UNAVAILABLE,
          Status.trailersFromThrowable(error) == trailers,
          Status.fromThrowable(sendError).getCode == Status.Code.UNAVAILABLE,
        )
      }
    },
  ) @@ TestAspect.timeout(10.seconds)
