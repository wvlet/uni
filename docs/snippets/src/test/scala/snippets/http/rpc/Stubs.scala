/* Names the rpc.md snippets use without defining them. */
package snippets.http.rpc

export wvlet.uni.http.Http
export wvlet.uni.http.rpc.{RPCClient, RPCDispatcher, RPCRouter, rpcIgnore}
export wvlet.uni.rx.{Rx, RxStream}

case class User(id: Long, name: String, email: String)
case class Project(id: Long, name: String)
case class Conversation(id: String)

trait UserService:
  def getUser(id: Long): User
  def createUser(name: String, email: String): User
  def listUsers(limit: Int = 10): Seq[User]

class UserServiceImpl extends UserService:
  def getUser(id: Long): User                       = User(id, "Alice", "alice@example.com")
  def createUser(name: String, email: String): User = User(1L, name, email)
  def listUsers(limit: Int): Seq[User]              = Nil

def impl: UserService = UserServiceImpl()
def router: RPCRouter = RPCRouter.of[UserService](impl)
