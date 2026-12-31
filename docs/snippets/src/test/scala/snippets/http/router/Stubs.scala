/* Names the router.md snippets use without defining them. */
package snippets.http.router

import wvlet.uni.http.{HttpMethod, Request, Response, RxHttpFilter, RxHttpHandler}
import wvlet.uni.rx.Rx

export wvlet.uni.http.HttpMethod
export wvlet.uni.http.router.{Endpoint, Router, RouterHandler, MapControllerProvider}

case class User(id: String)

class UserService:
  def findAll(): Seq[User] = Nil

class ItemService

def userService: UserService = UserService()
def itemService: ItemService = ItemService()

class TestController:
  @Endpoint(HttpMethod.GET, "/")
  def get(): String = ""

class UserController(userService: UserService) extends TestController
class ItemController(itemService: ItemService) extends TestController
class HealthController                         extends TestController
class SpecificController                       extends TestController
class GeneralController                        extends TestController
class PublicController                         extends TestController
class ProtectedController                      extends TestController
class InferenceController                      extends TestController
class MyController                             extends TestController

def router: Router   = Router.of[MyController]
def controller1: Any = MyController()
def controller2: Any = HealthController()

trait Container:
  def getInstance(cls: Class[?]): Any

def isAuthenticated(request: Request): Boolean = true

class PassThroughFilter extends RxHttpFilter:
  def apply(request: Request, next: RxHttpHandler): Rx[Response] = next.handle(request)

class AuthFilter    extends PassThroughFilter
class VersionFilter extends PassThroughFilter
