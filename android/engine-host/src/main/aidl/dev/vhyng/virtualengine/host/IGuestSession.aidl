package dev.vhyng.virtualengine.host;

interface IGuestSession {
    /**
     * First claim for a (slot, generation). Returns the launch payload JSON, or an
     * "ERR|CODE|message" string. Claims the lease parameters, not runtime readiness.
     * A repeated claim from the same process and generation is idempotent.
     */
    String claim(int slotId, long generation, IBinder client);

    /** The in-process guest runtime finished initializing; the slot may become ACTIVE. */
    boolean ready(int slotId, long generation);

    /** A host stub Activity mounted a guest Activity instance. Tags are per instance. */
    boolean mount(int slotId, long generation, int instance);

    /** A host stub Activity detached. Stale tags are ignored by the service. */
    void unmount(int slotId, long generation, int instance, boolean finishing);

    /**
     * Whether the guest process still runs components that must keep it alive
     * (for example started Services). An idle process with no mounted UI is stopped.
     */
    void components(int slotId, long generation, boolean running);

    /** The guest process no longer needs the session; ignored while another UI is mounted. */
    void requestStop(int slotId, long generation, boolean finishing);

    /** Initialization left the process unusable; stop it even if it has components. */
    boolean abort(int slotId, long generation);
}
