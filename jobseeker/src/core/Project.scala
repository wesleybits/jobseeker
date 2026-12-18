package jobseeker.core

import upickle.default.*

/** Super type of Projects. Projects are documentation of what the
  * Job Seeker has been up to.
  */
sealed trait Project derives ReadWriter

/** A public project is one where the sources and outputs are publically
  * available. Places like Gitlab, Github, and BitBucket offer listings of
  * public projects.
  *
  * @param name
  *   Name of the project.
  * @param description
  *   A terse description of what the project is
  * @param repoUrl
  *   Where the project is located
  * @param tech
  *   What tech was used for the project. This can include dependencies, build
  *   tooling, programming utilities, and source versioning.
  */
case class PublicProject(
    name: String,
    description: String,
    repoUrl: String,
    tech: Vector[String]
) extends Project

/** A private project is one where the sources and outputs aren't publically
  * listed, and likely the inner workings are protected by NDAs. These are
  * projects that were worked on while employed. While we can't offer their
  * sources, we can at least tersly list some to most of the tech used to build
  * it.
  *
  * @param name
  *   Public-ish name of the project
  * @param description
  *   Short descirption of what it did with only a high-level architectural
  *   description, leaving out specifics.
  * @param tech
  *   Tech used to realize this project. Only list things that are are of public
  *   knowlege. When in doubt, leave it out. Better that than be in violation of
  *   some forgotten NDA.
  */
case class PrivateProject(
    name: String,
    description: String,
    tech: Vector[String]
) extends Project
