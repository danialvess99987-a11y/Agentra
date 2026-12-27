package com.agentra.app.action

import com.google.gson.JsonObject
import com.google.gson.JsonParser

class ActionPlanner(
    private val screenWidth: Int = 1080,
    private val screenHeight: Int = 1920
) {
    companion object {
        const val MAX_ITERATIONS = 15
        const val MAX_FAILED_ATTEMPTS = 3
    }

    data class PlannedStep(
        val thoughts: List<String>,
        val actions: List<ActionExecutor.Action>
    )

    fun parsePlan(response: String): PlannedStep {
        val thoughts = mutableListOf<String>()
        val actions = mutableListOf<ActionExecutor.Action>()
        try {
            val cleaned = cleanResponse(response)
            val jsonArray = JsonParser.parseString(cleaned).asJsonArray
            jsonArray.forEach { element ->
                if (!element.isJsonObject) return@forEach
                val obj = element.asJsonObject
                val actionType = obj.get("action")?.asString?.uppercase()?.trim() ?: return@forEach
                if (actionType == "THOUGHT" || actionType == "REASONING") {
                    obj.get("thought")?.asString?.takeIf { it.isNotBlank() }?.let { thoughts.add(it) }
                    return@forEach
                }
                buildAction(actionType, obj)?.let { actions.add(it) }
            }
        } catch (_: Exception) {
            // Malformed JSON handled by returning empty plan
        }
        return PlannedStep(thoughts, actions)
    }

    fun parseActions(response: String): List<ActionExecutor.Action> = parsePlan(response).actions

    private fun buildAction(actionType: String, obj: JsonObject): ActionExecutor.Action? {
        val w = screenWidth.coerceAtLeast(1)
        val h = screenHeight.coerceAtLeast(1)

        return when (actionType) {
            "CLICK", "TAP" -> {
                val pos = extractPosition(obj)
                ActionExecutor.Action(
                    type = ActionExecutor.ActionType.TAP,
                    x = (pos.first * w).toInt(),
                    y = (pos.second * h).toInt(),
                    normalizedX = pos.first,
                    normalizedY = pos.second
                )
            }
            "DOUBLE_CLICK", "DOUBLE_TAP" -> {
                val pos = extractPosition(obj)
                ActionExecutor.Action(
                    type = ActionExecutor.ActionType.DOUBLE_TAP,
                    x = (pos.first * w).toInt(),
                    y = (pos.second * h).toInt(),
                    normalizedX = pos.first,
                    normalizedY = pos.second
                )
            }
            "LONG_PRESS" -> {
                val pos = extractPosition(obj)
                val duration = obj.get("duration")?.asInt ?: 1000
                ActionExecutor.Action(
                    type = ActionExecutor.ActionType.LONG_PRESS,
                    x = (pos.first * w).toInt(),
                    y = (pos.second * h).toInt(),
                    normalizedX = pos.first,
                    normalizedY = pos.second,
                    duration = duration
                )
            }
            "SWIPE" -> {
                val x1 = normalizeCoord(obj.get("x1")?.asFloat ?: 0.5f, w)
                val y1 = normalizeCoord(obj.get("y1")?.asFloat ?: 0.7f, h)
                val x2 = normalizeCoord(obj.get("x2")?.asFloat ?: 0.5f, w)
                val y2 = normalizeCoord(obj.get("y2")?.asFloat ?: 0.3f, h)
                ActionExecutor.Action(
                    type = ActionExecutor.ActionType.SWIPE,
                    x = (x1 * w).toInt(),
                    y = (y1 * h).toInt(),
                    normalizedX = x1,
                    normalizedY = y1,
                    params = mapOf(
                        "x1_norm" to x1, "y1_norm" to y1,
                        "x2_norm" to x2, "y2_norm" to y2,
                        "x1_abs" to (x1 * w).toInt(), "y1_abs" to (y1 * h).toInt(),
                        "x2_abs" to (x2 * w).toInt(), "y2_abs" to (y2 * h).toInt()
                    )
                )
            }
            "DRAG" -> {
                val x1 = normalizeCoord(obj.get("x1")?.asFloat ?: 0.5f, w)
                val y1 = normalizeCoord(obj.get("y1")?.asFloat ?: 0.7f, h)
                val x2 = normalizeCoord(obj.get("x2")?.asFloat ?: 0.5f, w)
                val y2 = normalizeCoord(obj.get("y2")?.asFloat ?: 0.3f, h)
                val duration = obj.get("duration")?.asInt ?: 1000
                ActionExecutor.Action(
                    type = ActionExecutor.ActionType.DRAG,
                    x = (x1 * w).toInt(),
                    y = (y1 * h).toInt(),
                    normalizedX = x1,
                    normalizedY = y1,
                    duration = duration,
                    params = mapOf(
                        "x1_norm" to x1, "y1_norm" to y1,
                        "x2_norm" to x2, "y2_norm" to y2,
                        "x1_abs" to (x1 * w).toInt(), "y1_abs" to (y1 * h).toInt(),
                        "x2_abs" to (x2 * w).toInt(), "y2_abs" to (y2 * h).toInt()
                    )
                )
            }
            "INPUT", "TYPE" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.TYPE,
                text = obj.get("text")?.asString ?: ""
            )
            "BACK" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.PRESS,
                key = "back"
            )
            "HOME" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.PRESS,
                key = "home"
            )
            "ENTER" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.PRESS,
                key = "enter"
            )
            "PRESS" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.PRESS,
                key = obj.get("key")?.asString?.lowercase() ?: "enter"
            )
            "LAUNCH", "OPEN", "APP_LAUNCH" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.LAUNCH,
                packageName = obj.get("package")?.asString
                    ?: obj.get("app")?.asString
                    ?: obj.get("name")?.asString
                    ?: ""
            )
            "WAIT" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.WAIT,
                duration = (obj.get("duration")?.asInt ?: 2).coerceIn(1, 15)
            )
            "SCROLL" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.SCROLL,
                direction = obj.get("direction")?.asString?.lowercase() ?: "up"
            )
            "HOVER" -> {
                val pos = extractPosition(obj)
                ActionExecutor.Action(
                    type = ActionExecutor.ActionType.HOVER,
                    x = (pos.first * w).toInt(),
                    y = (pos.second * h).toInt(),
                    normalizedX = pos.first,
                    normalizedY = pos.second
                )
            }
            "COPY" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.COPY,
                text = obj.get("text")?.asString
            )
            "SELECT_TEXT" -> {
                val hasCoords = obj.has("x") && obj.has("y")
                val pos = if (hasCoords) extractPosition(obj) else null
                ActionExecutor.Action(
                    type = ActionExecutor.ActionType.SELECT_TEXT,
                    x = pos?.let { (it.first * w).toInt() },
                    y = pos?.let { (it.second * h).toInt() },
                    normalizedX = pos?.first,
                    normalizedY = pos?.second,
                    text = obj.get("text")?.asString
                )
            }
            "FINISHED", "DONE" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.FINISHED,
                text = obj.get("summary")?.asString
            )
            "CALL_USER", "ASK_USER" -> ActionExecutor.Action(
                type = ActionExecutor.ActionType.CALL_USER,
                text = obj.get("reason")?.asString
            )
            else -> null
        }
    }

    private fun extractPosition(obj: JsonObject): Pair<Float, Float> {
        return try {
            val xVal = if (obj.has("x")) normalizeCoord(obj.get("x").asFloat, screenWidth) else 0.5f
            val yVal = if (obj.has("y")) normalizeCoord(obj.get("y").asFloat, screenHeight) else 0.5f
            Pair(xVal, yVal)
        } catch (_: Exception) {
            Pair(0.5f, 0.5f)
        }
    }

    private fun normalizeCoord(raw: Float, maxDimension: Int): Float {
        val normalized = if (raw > 1f) raw / maxDimension.coerceAtLeast(1) else raw
        return normalized.coerceIn(0f, 1f)
    }

    private fun cleanResponse(response: String): String {
        val cleaned = response.trim()
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start != -1 && end != -1 && end > start) {
            return cleaned.substring(start, end + 1)
        }
        val objStart = cleaned.indexOf('{')
        val objEnd = cleaned.lastIndexOf('}')
        if (objStart != -1 && objEnd != -1 && objEnd > objStart) {
            return "[${cleaned.substring(objStart, objEnd + 1)}]"
        }
        return "[$cleaned]"
    }
}
