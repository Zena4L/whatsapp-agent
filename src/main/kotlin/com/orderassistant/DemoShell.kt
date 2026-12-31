package com.orderassistant

import com.embabel.agent.api.invocation.AgentInvocation
import com.embabel.agent.core.AgentPlatform
import com.embabel.agent.domain.io.UserInput
import com.orderassistant.agent.ReviewedStory
import com.orderassistant.injected.InjectedDemo
import org.springframework.shell.core.command.annotation.Command
import org.springframework.stereotype.Component

@Component
class DemoShell(
    private val injectedDemo: InjectedDemo,
    private val agentPlatform: AgentPlatform,
) {

    @Command(description = "Demo")
    fun demo(): String {
        // Illustrate calling an agent programmatically,
        // as most often occurs in real applications.
        val reviewedStory = AgentInvocation
            .create(agentPlatform, ReviewedStory::class.java)
            .invoke(UserInput("Tell me a story about caterpillars"))
        return reviewedStory.content
    }

    @Command(description = "Invent an animal")
    fun animal(): String {
        return injectedDemo.inventAnimal().toString()
    }
}
