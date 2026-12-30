package ollama.schemas

import upickle.default.*
import upickle.implicits.key

case class SystemOneResult(
    model: String,
    answers: Map[String, Answer],
    usage: UsageReport
) derives Reader

case class UsageReport(input_tokens: Double, output_tokens: Double)
    derives Reader

@key("type")
sealed trait Answer derives Reader

@key("choice")
case class ChoiceAnswer(
    choice: String,
    probabilities: Map[String, Double],
    confidence: Double
) extends Answer

@key("noul")
case class NoulAnswer(
    noul: Double
) extends Answer

@key("score")
case class ScoreAnswer(
    score: Double,
    legend: Map[String, String],
    probabilities: Map[String, Double]
) extends Answer
