/* The controllers that the Routes object of openapi.md combines. */
package com.example.api

import wvlet.uni.http.HttpMethod
import wvlet.uni.http.router.Endpoint

class UserApi:
  @Endpoint(HttpMethod.GET, "/v1/users")
  def users(): String = ""

class AdminApi:
  @Endpoint(HttpMethod.GET, "/v1/admin")
  def admin(): String = ""
