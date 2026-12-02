/**
 * The stop contract that long-running work in both contexts honours: work consults a {@link
 * nz.sounie.blogmcp.shared.job.StopSignal} only at unit boundaries. JDK types only; depends on no
 * bounded context (ADR 0012).
 */
package nz.sounie.blogmcp.shared.job;
