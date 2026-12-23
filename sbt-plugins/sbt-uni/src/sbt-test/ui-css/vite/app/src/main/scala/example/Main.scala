package example

import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.ui.Button

@main
def run(): Unit = Button("Hello Vite").primary.renderTo("app")
