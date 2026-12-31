package com.orderassistant.agent

import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Cost
import com.embabel.agent.api.annotation.EmbabelComponent
import com.embabel.agent.api.common.ActionContext
import com.embabel.agent.api.common.OperationContext
import com.embabel.chat.AssistantMessage
import com.embabel.chat.Conversation
import com.embabel.chat.UserMessage
import org.springframework.context.annotation.Profile

/**
 * P3.4 agent actions, picked by Embabel's utility planner.
 *
 * A turn is: [understand] (triggered by the customer's [UserMessage]) produces a [TurnAnalysis]; then exactly one
 * of the route actions runs. Each route action's @Cost is 0 for its own route and 1 for any other, so the planner
 * picks the route [Router] chose. Button taps ([ButtonPress]) go straight to [confirmOrder] / [changeOrder].
 * Every route action returns [TurnHandled], which triggers nothing, so the process stops after one reply.
 * Replies go to the [WhatsAppOutbox] through [ActionContext.sendMessage] and are sent after the run.
 */
@EmbabelComponent
@Profile("!eval")
class ShopActions(private val brain: ShopBrain, private val recorder: TurnRecorder) {

    @Action(description = "Understand the customer's message", canRerun = true, trigger = UserMessage::class)
    fun understand(userMessage: UserMessage, turn: Turn, context: OperationContext): TurnAnalysis =
        brain.understand(turn, context.ai())

    @Cost(name = "proposeCost") fun proposeCost(analysis: TurnAnalysis?): Double = cost(analysis, Route.PROPOSE_ORDER)
    @Cost(name = "clarifyCost") fun clarifyCost(analysis: TurnAnalysis?): Double = cost(analysis, Route.CLARIFY)
    @Cost(name = "answerCost") fun answerCost(analysis: TurnAnalysis?): Double = cost(analysis, Route.ANSWER_QUESTION)
    @Cost(name = "statusCost") fun statusCost(analysis: TurnAnalysis?): Double = cost(analysis, Route.ORDER_STATUS)
    @Cost(name = "handOffCost") fun handOffCost(analysis: TurnAnalysis?): Double = cost(analysis, Route.HAND_OFF)
    @Cost(name = "greetCost") fun greetCost(analysis: TurnAnalysis?): Double = cost(analysis, Route.GREET)
    @Cost(name = "confirmCost") fun confirmCost(press: ButtonPress?): Double = if (press?.kind == ButtonPress.Kind.CONFIRM) 0.0 else 1.0
    @Cost(name = "changeCost") fun changeCost(press: ButtonPress?): Double = if (press?.kind == ButtonPress.Kind.CHANGE) 0.0 else 1.0

    @Action(description = "Propose the order with prices from the database", canRerun = true, trigger = TurnAnalysis::class, costMethod = "proposeCost")
    fun proposeOrder(analysis: TurnAnalysis, turn: Turn, context: ActionContext): TurnHandled =
        reply(context, turn, brain.propose(turn, analysis), Route.PROPOSE_ORDER, analysis)

    @Action(description = "Ask about the one missing detail", canRerun = true, trigger = TurnAnalysis::class, costMethod = "clarifyCost")
    fun clarify(analysis: TurnAnalysis, turn: Turn, context: ActionContext): TurnHandled =
        reply(context, turn, brain.clarify(turn, analysis), Route.CLARIFY, analysis)

    @Action(description = "Answer a question about products, delivery or the shop", canRerun = true, trigger = TurnAnalysis::class, costMethod = "answerCost")
    fun answerProductQuestion(analysis: TurnAnalysis, turn: Turn, conversation: Conversation, context: ActionContext): TurnHandled =
        reply(context, turn, brain.answer(turn, analysis, conversation, context.ai()), Route.ANSWER_QUESTION, analysis)

    @Action(description = "Tell the customer the status of their orders", canRerun = true, trigger = TurnAnalysis::class, costMethod = "statusCost")
    fun orderStatus(analysis: TurnAnalysis, turn: Turn, context: ActionContext): TurnHandled =
        reply(context, turn, brain.status(turn), Route.ORDER_STATUS, analysis)

    @Action(description = "Pass the conversation to the seller", canRerun = true, trigger = TurnAnalysis::class, costMethod = "handOffCost")
    fun handOffToSeller(analysis: TurnAnalysis, turn: Turn, context: ActionContext): TurnHandled =
        reply(context, turn, brain.handOff(turn, analysis), Route.HAND_OFF, analysis)

    @Action(description = "Greet, or redirect an off-topic message to the shop", canRerun = true, trigger = TurnAnalysis::class, costMethod = "greetCost")
    fun greet(analysis: TurnAnalysis, turn: Turn, context: ActionContext): TurnHandled =
        reply(context, turn, brain.greet(turn, analysis), Route.GREET, analysis)

    @Action(description = "Confirm the order: reserve stock", canRerun = true, trigger = ButtonPress::class, costMethod = "confirmCost")
    fun confirmOrder(press: ButtonPress, turn: Turn, context: ActionContext): TurnHandled =
        reply(context, turn, brain.confirm(turn, press), Route.CONFIRM_ORDER, null)

    @Action(description = "Start changing the proposed order", canRerun = true, trigger = ButtonPress::class, costMethod = "changeCost")
    fun changeOrder(press: ButtonPress, turn: Turn, context: ActionContext): TurnHandled =
        reply(context, turn, brain.change(turn, press), Route.CHANGE_ORDER, null)

    private fun reply(context: ActionContext, turn: Turn, message: AssistantMessage, route: Route, analysis: TurnAnalysis?): TurnHandled {
        context.sendMessage(message)
        recorder.recordSafely(turn, TurnRecord.of(route, analysis, orderOf(message)))
        return TurnHandled(route)
    }

    private fun orderOf(message: AssistantMessage) = when (message) {
        is ButtonsReply -> message.topic.orderId
        is ListReply -> message.topic.orderId
        is TextReply -> message.topic.orderId
        else -> null
    }

    companion object {
        fun cost(analysis: TurnAnalysis?, route: Route): Double = if (analysis?.route == route) 0.0 else 1.0
    }
}
