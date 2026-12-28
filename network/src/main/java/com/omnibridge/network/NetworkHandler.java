package com.omnibridge.network;

import org.agrona.DirectBuffer;

/**
 * Callback interface for network events.
 * All callbacks are invoked on the network I/O thread.
 */
public interface NetworkHandler {

    /**
     * Default number of bytes to read when no specific amount is requested.
     */
    int DEFAULT_BYTES_TO_READ = 8192;

    /**
     * Get the most bytes the handler wants from the next read. The event loop reads at most
     * this many, limited by the free space in the channel's read buffer.
     *
     * <ul>
     *   <li>A handler that frames any number of messages per read returns a cap: FIX sessions
     *       return their {@code read-cap-bytes} (default 2048), so one read may bring several
     *       messages and part of another, while the cap bounds how long the first reply waits
     *       behind a burst.</li>
     *   <li>A handler that reads one message at a time returns the exact bytes its framing
     *       needs next (header, then the rest of the message), as OUCH and SBE sessions do.</li>
     * </ul>
     *
     * @param channel the channel to read from
     * @return the number of bytes to read, or DEFAULT_BYTES_TO_READ if unspecified
     */
    default int getNumBytesToRead(TcpChannel channel) {
        return DEFAULT_BYTES_TO_READ;
    }

    /**
     * Called when a connection is established.
     * For acceptors, this is called for each accepted connection.
     * For connectors, this is called when the connection completes.
     *
     * @param channel the connected channel
     */
    void onConnected(TcpChannel channel);

    /**
     * Called when data is received on a channel.
     *
     * <p>The buffer contains received data starting at the given offset with the given length.
     * The handler should process the data and return the number of bytes consumed.</p>
     *
     * @param channel the channel that received data
     * @param buffer the DirectBuffer containing received data
     * @param offset the offset in the buffer where data starts
     * @param length the number of bytes of data available
     * @return the number of bytes consumed from the buffer
     */
    int onDataReceived(TcpChannel channel, DirectBuffer buffer, int offset, int length);

    /**
     * Called when a channel is disconnected.
     * This may be due to remote close, local close, or error.
     *
     * @param channel the disconnected channel
     * @param reason the reason for disconnection (may be null for clean close)
     */
    void onDisconnected(TcpChannel channel, Throwable reason);

    /**
     * Called when a connection attempt fails.
     *
     * @param remoteAddress the address that failed to connect
     * @param reason the cause of the failure
     */
    void onConnectFailed(String remoteAddress, Throwable reason);

    /**
     * Called when an acceptor fails to accept a connection.
     *
     * @param reason the cause of the failure
     */
    void onAcceptFailed(Throwable reason);
}
