package com.orderassistant.eval

import com.orderassistant.listening.ListenerMode
import org.springframework.boot.context.properties.ConfigurationProperties

/** Eval harness settings (application-eval.yml), overridable on the command line, e.g. --eval.run=a,c */
@ConfigurationProperties("eval")
data class EvalProperties(
    val data: String = "eval/synthetic",
    val catalog: String = "eval/catalog.json",
    val out: String = "eval/results",
    /** Which configs to run, comma-separated keys of [configs]. */
    val run: String = "a",
    val ollamaBaseUrl: String = "http://localhost:11434",
    val numCtx: Int = 8192,
    val configs: Map<String, RunConfig> = emptyMap(),
)

data class RunConfig(
    val description: String = "",
    val listenerModel: String,
    val listenerMode: ListenerMode = ListenerMode.CHAT,
    val extractorModel: String,
    /** Send the catalog vocabulary hint to the listener. */
    val listenerHint: Boolean = true,
)
