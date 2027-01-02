package com.anymindgroup.pubsub.grpc

import java.util.concurrent.atomic.AtomicReference
import java.util as ju

import zio.stm.TQueue
import zio.stream.ZStream
import zio.test.Assertion.*
import zio.test.{
  Gen,
  Live,
  Spec,
  TestAspect,
  TestEnvironment,
  ZIOSpecDefault,
  assert,
  assertCompletes,
  assertTrue,
  assertZIO,
  check,
}
import zio.{Chunk, Promise, Random, Ref, Schedule, Scope, ZIO, durationInt}

import com.anymindgroup.pubsub.AckOp
import com.anymindgroup.pubsub.grpc.internal.BidiStream
import com.google.pubsub.v1.pubsub.{ReceivedMessage, StreamingPullRequest, StreamingPullResponse}
object StreamingPullSubscriberSpec extends ZIOSpecDefault {

  trait TestBidiStream[A, B] extends BidiStream[A, B] {
    def send(request: A): Unit                = ()
    def awaitReady                            = ZIO.unit
    def responses: ZStream[Any, Throwable, B] = ZStream.empty
  }

  override def spec: Spec[TestEnvironment & Scope, Any] = suite("StreamingPullSubscriberSpec")(
    test("stream recovers on pull error") {
      val failUntilAttempt = 3

      def initStream(initCountRef: Ref[Int], ackedRef: AtomicReference[Vector[String]]) =
        initCountRef.get
          .map(initCount => testBidiStream(failPull = initCount < (failUntilAttempt - 1), ackedRef = ackedRef))
          .tap(_ => initCountRef.updateAndGet(_ + 1))

      for
        initCountRef <- Ref.make(0)
        processedRef <- Ref.make(0)
        ackedRef      = new AtomicReference(Vector.empty[String])
        ackQueue     <- TQueue.unbounded[(String, AckOp)].commit
        _            <- StreamingPullSubscriber
               .makeStream(
                 initStream(initCountRef, ackedRef),
                 ackQueue,
                 Schedule.recurs(failUntilAttempt + 1),
               )
               .mapZIO(e => processedRef.getAndUpdate(_ + 1) *> e._2.ack())
               .takeUntilZIO(_ => processedRef.get.map(_ > 0)) // take until first successfull processed
               .runCollect
        initCount      <- initCountRef.get
        processedCount <- processedRef.get
        ackedCount      = ackedRef.get().length
        _              <- assertTrue(processedCount == ackedCount)
      yield assertTrue(initCount == failUntilAttempt)
    },
    test("stream recovers on ack error") {
      val failUntilAttempt = 3

      def initStream(initCountRef: Ref[Int], ackedRef: AtomicReference[Vector[String]]) =
        initCountRef.get
          .map(t => testBidiStream(failSend = t < (failUntilAttempt - 1), ackedRef = ackedRef))
          .tap(_ => initCountRef.updateAndGet(_ + 1))

      for
        initCountRef <- Ref.make(0)
        processedRef <- Ref.make(0)
        ackedRef      = new AtomicReference(Vector.empty[String])
        ackQueue     <- TQueue.unbounded[(String, AckOp)].commit
        _            <- StreamingPullSubscriber
               .makeStream(initStream(initCountRef, ackedRef), ackQueue, Schedule.recurs(5))
               .mapZIO(e => processedRef.getAndUpdate(_ + 1) *> e._2.ack())
               .takeUntil(_ => ackedRef.get().length > 0) // take until first successfull ack
               .runDrain
        initCount      <- initCountRef.get
        processedCount <- processedRef.get
        ackedCount      = ackedRef.get().length
        _              <- assertTrue(processedCount == ackedCount)
      yield assertTrue(initCount == failUntilAttempt)
    },
    test("stream fails after maximum retry attempts") {
      val testBidiStream = new TestBidiStream[StreamingPullRequest, StreamingPullResponse] {
        override def responses = ZStream.fail(new Throwable("Some error"))
      }

      val maxRetries = 5
      val schedule   = Schedule.recurs(maxRetries)

      def initStream(counter: Ref[Int]) =
        counter.update(_ + 1).as(testBidiStream)

      for
        retryCounter <- Ref.make(-1)
        queue        <- TQueue.unbounded[(String, AckOp)].commit
        exit         <- StreamingPullSubscriber.makeStream(initStream(retryCounter), queue, schedule).runDrain.exit
        retries      <- retryCounter.get
        _            <- assert(retries)(equalTo(maxRetries))
      yield assert(exit)(fails(anything))
    },
    test("all processed messages are acked or nacked on interruption") {
      check(Gen.int(1, 10000), Gen.boolean) { (interruptOnCount, interruptWithFailure) =>
        for
          processedRef     <- Ref.make(Vector.empty[String])
          ackedRef          = new AtomicReference(Vector.empty[String])
          nackedRef         = new AtomicReference(Vector.empty[String])
          ackQueue         <- TQueue.unbounded[(String, AckOp)].commit
          interruptPromise <- Promise.make[Throwable, Unit]
          _                <-
            StreamingPullSubscriber
              .makeStream(
                ZIO.succeed(testBidiStream(ackedRef = ackedRef, nackedRef = nackedRef)),
                ackQueue,
                Schedule.stop,
              )
              .mapZIO { (msg, reply) =>
                (for
                  c <- processedRef.updateAndGet(_ :+ msg.ackId)
                  _ <- Live.live(Random.nextBoolean).flatMap {
                         case true  => reply.ack()
                         case false => reply.nack()
                       }
                yield c.size).uninterruptible.flatMap {
                  case s if s >= interruptOnCount =>
                    if interruptWithFailure then interruptPromise.fail(new Throwable("interrupt with error"))
                    else interruptPromise.succeed(())
                  case _ => ZIO.unit
                }
              }
              .interruptWhen(interruptPromise)
              .runDrain
              .exit
          processedAckIds  <- processedRef.get
          ackedAndNackedIds = ackedRef.get ++ nackedRef.get
          _                <- assertZIO(ackQueue.size.commit)(equalTo(0))
          _                <- assertTrue(processedAckIds.size >= interruptOnCount)
          _                <- assertTrue(ackedAndNackedIds.size == processedAckIds.size)
          _                <- assert(processedAckIds)(hasSameElements(ackedAndNackedIds))
        yield assertCompletes
      }
    } @@ TestAspect.samples(20),
    test("ack deadline of messages can be modified") {
      check(Gen.int(-100, 1000)) { seconds =>
        for
          modifiedRef <- ZIO.succeed(new AtomicReference(Vector.empty[(String, Int)]))
          ackQueue    <- TQueue.unbounded[(String, AckOp)].commit
          ackIds      <- StreamingPullSubscriber
                      .makeStream(
                        ZIO.succeed(testBidiStream(modifiedDeadlinesRef = modifiedRef)),
                        ackQueue,
                        Schedule.stop,
                      )
                      .mapZIO((msg, reply) => reply.modifyAckDeadline(seconds).as(msg.ackId))
                      .take(3)
                      .runCollect
          expectedSeconds = math.max(0, math.min(600, seconds))
        yield assertTrue(modifiedRef.get().sorted == ackIds.toVector.map((_, expectedSeconds)).sorted)
      }
    } @@ TestAspect.samples(500),
    test("outdated deadline modification is not sent after a newer one across request batches") {
      // newer 300s extension queued before an outdated 30s modification that was re-queued after a failure,
      // separated by more operations than fit into a single request
      val filler = Chunk.fromIterable((1 to 1500).map(i => s"filler-$i" -> AckOp.ModifyDeadline(60, seqNr = 100L + i)))
      val ops    = ("x" -> AckOp.ModifyDeadline(300, seqNr = 2)) +: filler :+ ("x" -> AckOp.ModifyDeadline(30, seqNr = 1))
      for
        queue   <- TQueue.unbounded[(String, AckOp)].commit
        _       <- queue.offerAll(ops).commit
        sent     = new AtomicReference(Vector.empty[StreamingPullRequest])
        res     <- StreamingPullSubscriber.processAckQueue(queue, recordingClientStream(sent), waitForOps = true)
        requests = sent.get()
        modified = requests.flatMap(r => r.modifyDeadlineAckIds.zip(r.modifyDeadlineSeconds))
      yield assertTrue(
        res.isEmpty,
        requests.size == 2,
        requests.forall(_.modifyDeadlineAckIds.size <= AckOp.maxAckIdsPerRequest),
        modified.size == 1501,
        modified.filter(_._1 == "x") == Vector("x" -> 300),
      )
    },
    test("failed request re-queues only unsent coalesced operations") {
      val ops = Chunk.fromIterable((1 to 1500).flatMap { i =>
        List(
          s"$i" -> AckOp.ModifyDeadline(30, seqNr = i.toLong),
          s"$i" -> AckOp.ModifyDeadline(300, seqNr = 10_000L + i),
        )
      })
      for
        queue  <- TQueue.unbounded[(String, AckOp)].commit
        _      <- queue.offerAll(ops).commit
        sent    = new AtomicReference(Vector.empty[StreamingPullRequest])
        failed <- StreamingPullSubscriber.processAckQueue(
                    queue,
                    recordingClientStream(sent, failOnRequest = Some(2)),
                    waitForOps = true,
                  )
        requeued <- queue.takeAll.commit
        sentIds   = sent.get().flatMap(_.modifyDeadlineAckIds)
      yield assertTrue(
        failed.isDefined,
        sentIds.size == AckOp.maxAckIdsPerRequest,
        requeued.size == 1500 - AckOp.maxAckIdsPerRequest,
        requeued.forall { case (_, op) =>
          op.isInstanceOf[AckOp.ModifyDeadline] && op.asInstanceOf[AckOp.ModifyDeadline].seconds == 300
        },
        (sentIds ++ requeued.map(_._1)).sorted == (1 to 1500).map(_.toString).toVector.sorted,
      )
    },
    test("interrupting the ack worker releases an unready stream") {
      for
        queue    <- TQueue.unbounded[(String, AckOp)].commit
        waiting  <- Promise.make[Nothing, Unit]
        released <- Promise.make[Nothing, Unit]
        stream    = new TestBidiStream[StreamingPullRequest, StreamingPullResponse] {
                   override def responses  = ZStream.never
                   override def awaitReady = waiting.succeed(()) *> ZIO.never
                 }
        _     <- queue.offer(("pending", AckOp.Ack)).commit
        fiber <- StreamingPullSubscriber
                   .makeStream(
                     ZIO.acquireRelease(ZIO.succeed(stream))(_ => released.succeed(())),
                     queue,
                     Schedule.stop,
                   )
                   .runDrain
                   .fork
        _         <- waiting.await
        _         <- fiber.interrupt
        done      <- released.isDone
        remaining <- queue.takeAll.commit
      yield assertTrue(done, remaining == Chunk("pending" -> AckOp.Ack))
    } @@ TestAspect.timeout(5.seconds),
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)

  def recordingClientStream(
    sent: AtomicReference[Vector[StreamingPullRequest]],
    failOnRequest: Option[Int] = None,
  ): TestBidiStream[StreamingPullRequest, StreamingPullResponse] =
    new TestBidiStream[StreamingPullRequest, StreamingPullResponse] {
      private val count                                = new ju.concurrent.atomic.AtomicInteger(0)
      override def send(r: StreamingPullRequest): Unit =
        if failOnRequest.contains(count.incrementAndGet()) then throw new Throwable("failed send")
        else { val _ = sent.updateAndGet(_ :+ r) }

    }

  def testBidiStream(
    failSend: Boolean = false,
    failPull: Boolean = false,
    ackedRef: AtomicReference[Vector[String]] = new AtomicReference[Vector[String]](Vector.empty),
    nackedRef: AtomicReference[Vector[String]] = new AtomicReference[Vector[String]](Vector.empty),
    modifiedDeadlinesRef: AtomicReference[Vector[(String, Int)]] =
      new AtomicReference[Vector[(String, Int)]](Vector.empty),
  ): BidiStream[StreamingPullRequest, StreamingPullResponse] =
    new TestBidiStream[StreamingPullRequest, StreamingPullResponse] {
      override def send(r: StreamingPullRequest): Unit =
        if failSend then throw new Throwable("failed ack")
        else {
          val _ = ackedRef.updateAndGet(_ ++ r.ackIds.toVector)

          val modifyIds = r.modifyDeadlineAckIds.toVector
          val deadlines = r.modifyDeadlineSeconds.toVector

          // both have to have the same size, otherwise it's not a valid request
          if modifyIds.length != deadlines.length then {
            throw new Throwable("getModifyDeadlineAckIdsList / getModifyDeadlineSecondsList don't match in size")
          }

          val modified = modifyIds.zip(deadlines)
          val _        = modifiedDeadlinesRef.updateAndGet(_ ++ modified)
          // deadline needs to be set to 0 to nack a message
          val _ = nackedRef.updateAndGet(_ ++ modified.collect { case (id, 0) => id })
        }

      override def responses =
        if failPull then ZStream.fail(new Throwable("fail pull"))
        else
          ZStream.repeatZIO(
            ZIO.succeed(
              StreamingPullResponse(receivedMessages = Seq(ReceivedMessage(ackId = ju.UUID.randomUUID().toString())))
            )
          )
    }
}
