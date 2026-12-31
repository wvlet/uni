/* Names the design.md snippets use without defining them. */
package snippets.core.design

class A
class AImpl extends A
case class B(id: Int)
class S
class ES
class D1
class D2
case class P(d1: D1, d2: D2)

case class AppConfig(appName: String)
class App:
  def run(): Unit = ()

class ComputeService:
  def calculate(): Int = 42

class DatabasePool:
  def initialize(): Unit = ()
  def connect(): Unit    = ()
  def close(): Unit      = ()

def openConnection(name: String): AutoCloseable = () => ()

class RequestContext
def processRequest(ctx: RequestContext): Unit = ()

trait Logger
class ConsoleLogger extends Logger
trait DatabaseService
class PostgresDatabase extends DatabaseService
trait Cache
class InMemoryCache extends Cache
class RedisCache    extends Cache

case class User(email: String)
trait UserService:
  def createUser(email: String): User

class UserServiceImpl extends UserService:
  def createUser(email: String): User = User(email)

trait EmailService
class SmtpEmailService extends EmailService
trait UserRepository
class PostgresUserRepository extends UserRepository
class InMemoryUserRepository extends UserRepository

export wvlet.uni.design.Design
