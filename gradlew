#!/bin/sh
APP_HOME=$(dirname "$(readlink -f "$0")")
JAVA_EXE=${JAVA_HOME:+$JAVA_HOME/bin/}java
CLASSPATH="$APP_HOME/gradle/wrapper/gradle-wrapper.jar"
exec "$JAVA_EXE" -Xmx64m -Xms64m -Dorg.gradle.appname=gradlew -classpath "$CLASSPATH" org.gradle.wrapper.GradleWrapperMain "$@"
