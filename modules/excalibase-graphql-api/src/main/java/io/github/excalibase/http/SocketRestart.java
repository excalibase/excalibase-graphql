package io.github.excalibase.http;

/** Whether the engine is stopping and closing its WebSockets itself. */
public interface SocketRestart {

    boolean closingSockets();
}
