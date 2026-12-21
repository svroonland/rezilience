# Rate Limiter

`RateLimiter` limits the number of calls to some resource to a maximum number in some interval. It is similar to Bulkhead, but while Bulkhead limits the number of concurrent calls, RateLimiter limits the rate of calls.

RateLimiter is created without type parameters and allows any effect with any environment and error channel to be called under the protection of rate limiting.

## Usage

```scala
import zio._
import zio.duration._
import nl.vroste.rezilience._

// We use Throwable as error type in this example
def myCallToExternalResource(someInput: String): ZIO[Any, Throwable, Int] = ???

val rateLimiter: ZIO[Scope, Nothing, RateLimiter] = RateLimiter.make(max = 10, interval = 1.second)

ZIO.scoped {
  rateLimiter.flatMap { rateLimiter =>
    val result: ZIO[Any, Throwable, Int] =
      rateLimiter(myCallToExternalResource("some input"))
  }
}
```

_NOTE: for typical use cases of resource usage protection, limiting the number of concurrent calls/usage is preferable over limiting the rate of calls. See this [excellent talk by Jon Moore](https://www.youtube.com/watch?v=m64SWl9bfvk) on the subject.

## Metrics

When `RateLimiter.make` is called with the `metricLabels` parameter, the following metrics will be recorded, tagged with the given labels:

* rezilience_rate_limiter_queued: current number of calls waiting in the queue
* rezilience_rate_limiter_enqueued: total number of calls that have been queued
* rezilience_rate_limiter_queued_time: histogram of time (in milliseconds) spent waiting in the queue before a call starts

The bucket boundaries for `rezilience_rate_limiter_queued_time` can be customized via the `queuedTimeBuckets` parameter. The default buckets (in milliseconds) are `10, 100, 250, 500, 1000, 2500, 10000`.

See [ZIO metrics documentation](https://zio.dev/reference/observability/metrics/) for more information on how to integrate this with your observability tooling.
