/** Skwer client. One file, no dependencies. Docs: docs/API.md */
export type Status = "connecting" | "live" | "offline";
/** Any JSON value. Objects are merged field by field by `set`. */
export type Json = any;
/** One thing in the shared world. Treat it as read-only. */
export interface Entity<T = Json> {
    readonly key: string;
    readonly value: T;
    /** Peer id of the owner, or null when anyone may write. */
    readonly owner: string | null;
    /** True when this client is the owner. */
    readonly mine: boolean;
    /** Grows with every accepted change. */
    readonly version: number;
    /** Server time of the last change, in ms. */
    readonly at: number;
}
export interface Peer {
    /** Id of this connection. Two tabs have two ids. */
    readonly id: string;
    /** Durable id of the browser profile. Two tabs share it. */
    readonly player: string;
}
export interface SetOptions {
    /** "session" entities disappear when their creator leaves. Default: "persistent". */
    life?: "persistent" | "session";
    /** Most sends per second for this key. Values in between are skipped. Default: the server tick (about 15). */
    hz?: number;
}
export interface Rejection {
    readonly key: string;
    readonly reason: string;
}
export interface JoinOptions {
    /** "auto" uses a key pair when the browser allows it, "guest" never does. Default: "auto". */
    identity?: "auto" | "guest";
}
export type Unsubscribe = () => void;
export interface Me {
    /** "player/" + w.id */
    readonly key: string;
    readonly value: Json;
    /** Merge fields into my entity. It disappears when I leave. */
    set(patch: Record<string, Json>, opts?: {
        hz?: number;
    }): void;
}
export interface Shared {
    get<T = Json>(key: string): T | undefined;
    set(key: string, value: Json): void;
}
export interface World {
    /** Id of this connection. Empty until `ready`. Changes if the server forgot us. */
    readonly id: string;
    /** Durable id of this browser profile. Empty until `ready`. */
    readonly player: string;
    readonly topic: string;
    readonly status: Status;
    /** Resolves when the whole world has arrived for the first time. Rejects if the server refuses us. */
    readonly ready: Promise<void>;
    /** Everyone else in this topic. */
    readonly peers: Peer[];
    readonly me: Me;
    readonly shared: Shared;
    /** Server clock in ms, the same for everyone. */
    now(): number;
    get<T = Json>(key: string): Entity<T> | undefined;
    list<T = Json>(pattern?: string): Entity<T>[];
    set(key: string, patch: Json, opts?: SetOptions): void;
    update<T = Json>(key: string, fn: (old: T | undefined) => T | undefined): Promise<T | undefined>;
    delete(key: string): void;
    claim(key: string): Promise<boolean>;
    release(key: string): void;
    send(type: string, data?: Json, to?: string): void;
    on(ev: "change", pattern: string, cb: (e: Entity, prev?: Entity) => void): Unsubscribe;
    on(ev: "delete", pattern: string, cb: (last: Entity) => void): Unsubscribe;
    on(ev: "event", type: string, cb: (data: Json, from: string) => void): Unsubscribe;
    on(ev: "join" | "leave", cb: (peer: Peer) => void): Unsubscribe;
    on(ev: "status", cb: (status: Status) => void): Unsubscribe;
    on(ev: "reject", cb: (r: Rejection) => void): Unsubscribe;
    leave(): void;
}
/** Reads the topic from the page address (#name). If there is none, makes a secret one and puts it there. */
export declare function topicFromURL(prefix?: string): string;
/**
 * Turns what a person typed into a topic of this game: gameTopic("town", "Bartek's World") is "town/bartek-s-world".
 * Also takes a shared link, or a topic made here before. Without a name it makes a secret one.
 */
export declare function gameTopic(game: string, name?: string): string;
/** Join a shared world. Address: "host/topic", for example "localhost:8080/my-secret-topic". */
export declare function join(address: string, opts?: JoinOptions): World;
export interface SmoothOptions {
    /** How far in the past others are shown, in ms. Default: 200. */
    delay?: number;
    /** Which number fields glide. Default: all. Name them when the entity also holds counters. */
    fields?: string[];
    /** A step of any gliding field larger than this is a jump and is shown at once. Default: never. */
    snap?: number;
    /** Fields that are angles in radians and turn the short way round. Default: ["rot"]. */
    angles?: string[];
}
/**
 * Value of an entity for drawing: numbers glide between updates instead of jumping.
 * My own entities are returned as they are. Call it once per frame.
 */
export declare function smooth<T = Json>(w: World, key: string, opts?: SmoothOptions): T | undefined;
