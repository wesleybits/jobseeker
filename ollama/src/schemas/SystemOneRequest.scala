package ollama.schemas

import upickle.default.*
import upickle.implicits.{key}

case class SystemOneRequest(
  model: String,
  state: String,
  questions: Map[String, Question]
) derives Writer

case class NoulCriteria(`true`: Option[String], `false`: Option[String]) derives Writer

object NoulCriteria:
  def ifTrue(explanation: String): NoulCriteria = NoulCriteria(Some(explanation), None)
  def ifFalse(explanation: String): NoulCriteria = NoulCriteria(None, Some(explanation))

@key("type")
sealed trait Question derives Writer

@key("choice")
case class Choice(instructions: String, criteria: Map[String, String] = Map.empty) extends Question:
  def :+(kv: (String, String)): Choice =
    copy(criteria = criteria + kv)

@key("noul")
case class Noul(instructions: String, criteria: Option[NoulCriteria] = None) extends Question:
  def ifTrue(explanation: String): Noul =
    copy(
      criteria = Some(criteria
        .fold(NoulCriteria.ifTrue(explanation)): crit =>
          crit.copy(`true` = Some(explanation))))

  def ifFalse(explanation: String): Noul =
    copy(
      criteria = Some(criteria
        .fold(NoulCriteria.ifFalse(explanation)): crit =>
          crit.copy(`false` = Some(explanation))))

@key("score")
case class Score(instructions: String, criteria: Vector[String] = Vector.empty) extends Question:
  def :+(label: String): Score =
    copy(criteria = criteria :+ label)


