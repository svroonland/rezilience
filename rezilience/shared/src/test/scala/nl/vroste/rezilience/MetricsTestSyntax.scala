package nl.vroste.rezilience

import zio.{ Task, ZIO }
import zio.metrics.{ MetricKey, MetricState }

object MetricsTestSyntax {
  implicit class MetricKeyOps[Type](val metricKey: MetricKey[Type]) extends AnyVal {
    def current[Out <: MetricState[Type]]: Task[Option[Out]] =
      ZIO.metrics.map {
        _.metrics.collectFirst {
          case metricPair if metricPair.metricKey == metricKey =>
            metricPair.metricState.asInstanceOf[Out]
        }
      }
  }
}
