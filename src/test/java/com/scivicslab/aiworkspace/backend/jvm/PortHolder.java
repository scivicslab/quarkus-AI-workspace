package com.scivicslab.aiworkspace.backend.jvm;

import java.net.ServerSocket;

/**
 * A stand-in for a tool whose process this portal no longer tracks: it only listens on a port until it is
 * killed. The second argument is a jar name, there so that the command line names the tool's jar the way a
 * real tool's does.
 */
public final class PortHolder {
    public static void main(String[] args) throws Exception {
        try (ServerSocket server = new ServerSocket(Integer.parseInt(args[0]))) {
            System.out.println("listening");
            System.out.flush();
            // Blocks in accept, held by the socket; nothing here waits on a timer.
            server.accept().getInputStream().read();
        }
    }
}
