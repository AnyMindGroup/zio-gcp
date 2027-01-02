package com.anymindgroup.pubsub.grpc

import zio.stm.TQueue
import zio.stream.{ZStream, ZStreamAspect}
import zio.{Cause, Chunk, Promise, RIO, Schedule, Scope, UIO, ZIO, ZIOAspect, durationInt}

import com.anymindgroup.pubsub.grpc.internal.{BidiStream, GrpcClient}
import com.anymindgroup.pubsub.{AckOp, AckReply, SubscriptionName}
import com.google.pubsub.v1.pubsub.{GetSubscriptionRequest, StreamingPullRequest, StreamingPullResponse}
import io.grpc.Status

private[pubsub] object StreamingPullSubscriber {
  val defaultRetrySchedule: Schedule[Any, Throwable, Any] = {
    val maxConsecutiveAttempts   = 5
    val consecutiveAttemptWithin = 10.seconds

    (Schedule.recurs(maxConsecutiveAttempts) && Schedule.identity[Throwable])
      .resetAfter(consecutiveAttemptWithin)
      .addDelayZIO { (consecutiveAttemptCount, err) =>
        val delay = 1.second

        (err match
          // https://cloud.google.com/pubsub/docs/pull#streamingpull_api
          // The StreamingPull API keeps an open connection.
          // The Pub/Sub servers recurrently close the connection after a time period to avoid a long-running sticky connection.
          case e if Status.fromThrowable(e).getCode == Status.Code.UNAVAILABLE =>
            ZIO.logInfo(s"Recovering connection in ${delay.getSeconds()}s").as(delay)
          case _ =>
            ZIO
              .logInfoCause(
                s"Trying to recover connection in ${delay.toSeconds()}s from unexpected cause",
                Cause.fail(err),
              )
              .as(delay)
        ) @@ ZIOAspect.annotated(
          "consecutiveAttempts" -> s"${consecutiveAttemptCount.toString()} / ${maxConsecutiveAttempts.toString()}"
        )
      }
  }

  private[pubsub] def processAckQueue(
    ackQueue: TQueue[(String, AckOp)],
    clientStream: BidiStream[StreamingPullRequest, StreamingPullResponse],
    waitForOps: Boolean,
  ): UIO[Option[Cause[Throwable]]] =
    // Only waiting for work or write readiness is interruptible. Requeue unsent operations before exiting.
    ZIO.uninterruptibleMask { restore =>
      // Interrupting a destructive wait could lose a batch before the sender can requeue it.
      val wait = if waitForOps then restore(ackQueue.peek.commit.unit) else ZIO.unit
      (wait *> ackQueue.takeAll.commit).flatMap { ops =>
        // coalesce before splitting into requests so that an outdated deadline modification
        // can't be sent in a later request than a newer one for the same ack id
        sendAckBatches(ackQueue, clientStream, restore, AckOp.coalesce(ops).grouped(AckOp.maxAckIdsPerRequest).toList)
      }
    }

  private def sendAckBatches(
    ackQueue: TQueue[(String, AckOp)],
    clientStream: BidiStream[StreamingPullRequest, StreamingPullResponse],
    restore: ZIO.InterruptibilityRestorer,
    batches: List[Chunk[(String, AckOp)]],
  ): UIO[Option[Cause[Throwable]]] =
    batches match
      case Nil           => ZIO.none
      case batch :: rest =>
        (restore(clientStream.awaitReady) *> ZIO.attempt(clientStream.send(toStreamingPullRequest(batch))))
          .foldCauseZIO(
            // place the failed and all remaining unsent operations back into the queue
            c => ackQueue.offerAll(batches.flatten).commit.as(Some(c)),
            _ => sendAckBatches(ackQueue, clientStream, restore, rest),
          )

  private def toStreamingPullRequest(batch: Chunk[(String, AckOp)]): StreamingPullRequest = {
    val (ackIds, modifications) = AckOp.partition(batch)
    val modifyDeadlines         = modifications.toList

    StreamingPullRequest(
      ackIds = ackIds,
      modifyDeadlineSeconds = modifyDeadlines.map(_._2.seconds),
      modifyDeadlineAckIds = modifyDeadlines.map(_._1),
    )
  }

  private[pubsub] def makeStream(
    initBidiStream: RIO[Scope, BidiStream[StreamingPullRequest, StreamingPullResponse]],
    ackQueue: TQueue[(String, AckOp)],
    retrySchedule: Schedule[Any, Throwable, ?],
  ): GrpcStream = ZStream.unwrapScoped {
    for
      bidiStream <- initBidiStream
      failed     <- Promise.make[Throwable, Nothing]
      // Scope finalizers run in reverse order. Stop the worker before draining and closing the call.
      _ <- ZIO.addFinalizer(
             processAckQueue(ackQueue, bidiStream, waitForOps = false).interruptible.timeout(2.seconds).unit
           )
      _ <- processAckQueue(ackQueue, bidiStream, waitForOps = true).flatMap {
             case None        => ZIO.unit
             case Some(cause) => ZIO.failCause(cause)
           }.forever.catchAllCause(failed.failCause(_)).forkScoped
    yield bidiStream.responses.interruptWhen(failed).mapConcat(_.receivedMessages).map { message =>
      val reply = new AckReply:
        def ack(): UIO[Unit]                           = ackQueue.offer((message.ackId, AckOp.Ack)).commit.uninterruptible.unit
        def modifyAckDeadline(seconds: Int): UIO[Unit] =
          AckOp.modifyDeadline(seconds).flatMap(op => ackQueue.offer((message.ackId, op)).commit).uninterruptible.unit
      (message, reply)
    }
  }.retry(retrySchedule)

  def makeRawStream(
    subscriptionName: SubscriptionName,
    retrySchedule: Schedule[Any, Throwable, ?],
    client: GrpcClient,
  ): RIO[Scope, GrpcStream] = for
    subscription <- client.unary(Methods.getSubscription, GetSubscriptionRequest(subscriptionName.fullName))
    initial       = StreamingPullRequest(
                subscription = subscriptionName.fullName,
                streamAckDeadlineSeconds = subscription.ackDeadlineSeconds,
              )
    ackQueue <- ZIO.acquireRelease(TQueue.unbounded[(String, AckOp)].commit)(_.shutdown.commit)
  yield makeStream(client.bidi(Methods.streamingPull, initial), ackQueue, retrySchedule) @@ ZStreamAspect.annotated(
    "subscription_name"         -> subscriptionName.fullName,
    "subscription_ack_deadline" -> s"${subscription.ackDeadlineSeconds}s",
  )
}
