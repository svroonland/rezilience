package nl.vroste.rezilience
import zio.metrics.{ Metric, MetricKeyType, MetricLabel }
import zio.stream.ZStream
import zio.{ durationInt, Duration, _ }

import java.util.concurrent.TimeUnit

/**
 * Limits the number of calls to a resource to a maximum amount in some interval
 *
 * Uses a token bucket algorithm
 *
 * Note that only the moment of starting the effect is rate limited: the number of concurrent executions is not bounded.
 * For that you may use a Bulkhead
 *
 * Calls are queued up in an unbounded queue until capacity becomes available.
 */
trait RateLimiter { self =>

  /**
   * Execute the task with RateLimiter protection
   *
   * The effect returned by this method can be interrupted, which is handled as follows:
   *   - If the task is still waiting in the rate limiter queue, it will not start execution. It will also not count for
   *     the rate limiting or hold back other uninterrupted queued tasks.
   *   - If the task has already started executing, interruption will interrupt the task and will complete when the
   *     task's interruption is complete.
   *
   * @param task
   *   Task to execute. When the rate limit is exceeded, the call will be postponed.
   */
  def apply[R, E, A](task: ZIO[R, E, A]): ZIO[R, E, A]

  def toPolicy: Policy[Any] = new Policy[Any] {
    override def apply[R, E1 <: Any, A](f: ZIO[R, E1, A]): ZIO[R, Policy.PolicyError[E1], A] =
      self(f).mapError(Policy.WrappedError(_))
  }
}

object RateLimiter {

  /**
   * Creates a RateLimiter as Managed resource
   *
   * Note that the maximum number of calls is spread out over the interval, i.e. 10 calls per second means that 1 call
   * can be made every 100 ms. Up to `max` calls can be saved up. The maximum is immediately available when starting the
   * RateLimiter
   *
   * @param max
   *   Maximum number of calls in each interval
   * @param interval
   *   Interval duration
   * @param metricLabels
   *   Set of labels to annotate metrics with, to distinguish this rate limiter from others in the same application. No
   *   metrics are recorded if None is passed.
   * @param queuedTimeBuckets
   *   Upper boundaries (in milliseconds) for the `rezilience_rate_limiter_queued_time` histogram buckets. Only used
   *   when `metricLabels` is provided.
   * @return
   *   RateLimiter
   */
  def make(
    max: Int,
    interval: Duration = 1.second,
    metricLabels: Option[Set[MetricLabel]] = None,
    queuedTimeBuckets: Chunk[Double] = DefaultQueuedTimeBuckets
  ): ZIO[Scope, Nothing, RateLimiter] =
    for {
      q <- Queue
             .bounded[(Ref[Boolean], UIO[Any], Long)](
               Util.nextPow2(max)
             ) // Power of two because it is a more efficient queue implementation
      metrics = metricLabels.map(RateLimiterMetrics(_, queuedTimeBuckets))
      _      <- initializeMetrics(metrics)
      _      <- ZStream
                  .fromQueue(q, maxChunkSize = 1)
                  .filterZIO { case (interrupted, _, _) => interrupted.get.map(!_) }
                  .throttleShape(max.toLong, interval, max.toLong)(_.size.toLong)
                  .mapZIOParUnordered(Int.MaxValue) { case (_, effect, _) => effect }
                  .runDrain
                  .forkScoped
    } yield new RateLimiter {
      override def apply[R, E, A](task: ZIO[R, E, A]): ZIO[R, E, A] = for {
        start                  <- Promise.make[Nothing, Unit]
        done                   <- Promise.make[Nothing, Unit]
        interruptedRef         <- Ref.make(false)
        enqueuedRef            <- Ref.make(false)
        enqueueTime            <- Clock.currentTime(TimeUnit.MILLISECONDS)
        action                  = recordStart(metrics, enqueueTime) *> start.succeed(()) *> done.await
        onInterruptOrCompletion =
          ZIO.uninterruptible {
            ZIO.whenZIO(enqueuedRef.get.zipWith(start.isDone)(_ && !_))(
              withMetrics(metrics)(_.queued.decrement).ignore
            ) *> interruptedRef.set(true) *> done.succeed(())
          }
        result                 <-
          ZIO.scoped[R] {
            ZIO.acquireReleaseInterruptible(
              q.offer((interruptedRef, action, enqueueTime))
                .flatMap {
                  case true  =>
                    ZIO.uninterruptible(
                      enqueuedRef.set(true) *> withMetrics(metrics)(m => m.queued.increment *> m.enqueued.increment)
                    )
                  case false => ZIO.unit
                }
                .onInterrupt(onInterruptOrCompletion)
            )(onInterruptOrCompletion) *> start.await *> task
          }
      } yield result
    }

  private def recordStart(metrics: Option[RateLimiterMetrics], enqueueTime: Long): UIO[Unit] =
    withMetrics(metrics) { m =>
      Clock.currentTime(TimeUnit.MILLISECONDS).flatMap { now =>
        val queuedTime = (now - enqueueTime).toDouble
        m.queued.decrement *> m.queuedTime.update(queuedTime)
      }
    }

  private def withMetrics(metrics: Option[RateLimiterMetrics])(f: RateLimiterMetrics => UIO[Unit]): UIO[Unit] =
    ZIO.fromOption(metrics).flatMap(f).ignore

  private def initializeMetrics(metrics: Option[RateLimiterMetrics]): UIO[Unit] =
    withMetrics(metrics)(m => m.queued.set(0.0) *> m.enqueued.update(0L))

  private[rezilience] case class RateLimiterMetrics(
    queued: Metric.Gauge[Double],
    enqueued: Metric.Counter[Long],
    queuedTime: Metric.Histogram[Double]
  )

  private object RateLimiterMetrics {
    def apply(labels: Set[MetricLabel], queuedTimeBuckets: Chunk[Double]): RateLimiterMetrics =
      RateLimiterMetrics(
        queued = Metric.gauge("rezilience_rate_limiter_queued").tagged(labels),
        enqueued = Metric.counter("rezilience_rate_limiter_enqueued").tagged(labels),
        queuedTime = Metric
          .histogram(
            "rezilience_rate_limiter_queued_time",
            MetricKeyType.Histogram.Boundaries.fromChunk(queuedTimeBuckets)
          )
          .tagged(labels)
      )
  }

  private val DefaultQueuedTimeBuckets: Chunk[Double] = Chunk(10.0, 100.0, 250.0, 500.0, 1000.0, 2500.0, 10000.0)
}
