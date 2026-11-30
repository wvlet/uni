/* Names the fixtures.md snippets use without defining them. */
package snippets.unitest.fixtures

case class User(name: String)

trait UserRepository:
  def save(user: User): Unit
  def findByName(name: String): Option[User]

class InMemoryUserRepository extends UserRepository:
  private val users                          = scala.collection.mutable.Map.empty[String, User]
  def save(user: User): Unit                 = users(user.name) = user
  def findByName(name: String): Option[User] = users.get(name)

trait UserService:
  def createUser(name: String): User

class UserServiceImpl(repo: UserRepository) extends UserService:
  def createUser(name: String): User =
    val user = User(name)
    repo.save(user)
    user
