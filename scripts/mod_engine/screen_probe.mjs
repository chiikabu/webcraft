// DevTools takes a fresh modifier mask for every keyboard, pointer and
// wheel event. SDL releases stale modifier keys when a mask omits them.
export function withModifiers(send) {
    const held=new Map();
    const bits=new Map([["Alt",1],["Control",2],["Meta",4],["Shift",8]]);
    return (method,event)=>{
        if (method==="Input.dispatchKeyEvent") {
            const bit=bits.get(event.key);
            if (bit) {
                if (event.type==="keyUp") held.delete(event.code);
                else if (event.type==="rawKeyDown" || event.type==="keyDown") held.set(event.code,bit);
            }
        } else if (method!=="Input.dispatchMouseEvent") return send(method,event);
        if (!held.size) return send(method,event);
        let modifiers=event.modifiers||0;
        for (const bit of held.values()) modifiers|=bit;
        return send(method,{...event,modifiers});
    };
}

// A held use key can repeat after four game ticks. For a tap, queue both
// messages in order before waiting for either browser acknowledgement.
export async function pressButton({send,sleep},button,hold) {
    const mouse=(type,buttons)=>send("Input.dispatchMouseEvent",
        {type,x:512,y:384,button,clickCount:1,buttons});
    const down=mouse("mousePressed",button==="left"?1:2);
    if (hold===0) {
        await Promise.all([down,mouse("mouseReleased",0)]);
    } else {
        try {
            await down;
            if (typeof hold==="function") await hold();
            else await sleep(hold);
        } finally {
            await mouse("mouseReleased",0);
        }
    }
    await sleep(800);
}

// For a verified menu slot, enqueue both edges in order. The caller
// observes the inventory transition before sending the next transaction.
// Never retry just one edge after a failed acknowledgement.
export async function tapSlot(send,x,y,button="left") {
    if (button!=="left" && button!=="right") throw Error("Unsupported slot click");
    const edge=(type,buttons)=>send("Input.dispatchMouseEvent",{type,x,y,button,buttons,clickCount:1});
    await Promise.all([edge("mousePressed",button==="right" ? 2 : 1),edge("mouseReleased",0)]);
}

// A menu can become visible before the browser releases the pointer. A
// recenter can then replace the first move. Only repeat motion, never input
// that changes inventory state. Integer menu indices include the result slot.
export async function hoverSlot({move,ev,sleep,waitEv},x,y,index,gate) {
    if (!Number.isInteger(index) || index<0) throw Error("Invalid menu slot");
    if (gate) {
        if (!gate.expression || !gate.what || typeof gate.record!=="function") throw Error("Invalid slot transition");
        const observed=await waitEv("!document.pointerLockElement && ("+gate.expression+")",20000,gate.what);
        gate.record(observed);
    } else await waitEv("!document.pointerLockElement",10000,"pointer release for slot "+index);
    const hovered=`!document.pointerLockElement && (${screenProbe})("pointer")===${index}`;
    await move(x,y);
    // Acknowledged motion may already have reached the game's mouse handler.
    // Trust its current hit test, never the previous frame's hovered slot.
    if (await ev(hovered)) return;
    for (const delay of [180,350,700,1400]) {
        await sleep(delay);
        if (await ev(hovered)) return;
        // Stay inside the slot, even when the pointer is already at center.
        await move(x+1,y);
        await sleep(80);
        await move(x,y);
    }
    await waitEv(hovered,15000,"hover on slot "+index);
}

// Read the current screen through the Java bridge. Use the returned coordinates
// for real mouse input. Never change slot, cursor or menu state from the probe.
export function screenProbe(mode, r = globalThis.__minecraftEngineSite.engine.runtime, contentsOf) {
    const mc = "net/minecraft/client/Minecraft";
    const gui = "net/minecraft/client/gui/";
    const base = gui + "screens/Screen";
    const playerMenu = gui + "screens/inventory/AbstractContainerScreen";
    const widget = gui + "components/AbstractWidget";
    const stackType = "Lnet/minecraft/world/item/ItemStack;";
    const slotType = "net/minecraft/world/inventory/Slot";
    const client = r.invokeStatic(mc, "getInstance", "()L" + mc + ";", []);
    const view = r.getField(client, mc, "gui", "L" + gui + "Gui;");
    const call = (obj, method, desc, args = []) => r.invokeVirtual(obj, method, desc, args);
    const screen = call(view, "screen", "()L" + base + ";");
    if (!screen) return null;
    if (mode === "hover" || mode === "pointer") {
        if (!r.isInstanceOf(screen,playerMenu)) return null;
        let hovered=r.getField(screen,playerMenu,"hoveredSlot","L"+slotType+";");
        // A container can restore its previous hoveredSlot when it finishes
        // rendering. Ask the click handler's own hit test at the live game
        // pointer in that case. Never substitute the requested coordinates.
        if (!hovered || mode === "pointer") {
            const mouse=r.getField(client,mc,"mouseHandler","Lnet/minecraft/client/MouseHandler;");
            if (!mouse) return null;
            const type="Lcom/mojang/blaze3d/platform/Window;";
            const window=call(client,"getWindow","()"+type);
            const scaled=axis=>call(mouse,"getScaled"+axis+"Pos","("+type+")D",[window]);
            const point=[scaled("X"),scaled("Y")];
            if (!point.every(Number.isFinite)) return null;
            hovered=r.invokeSpecial(screen,playerMenu,"getHoveredSlot","(DD)L"+slotType+";",point);
        }
        return hovered ? r.getField(hovered,slotType,"index","I") : null;
    }
    const width = r.getField(screen, base, "width", "I");
    const height = r.getField(screen, base, "height", "I");
    if (!width || !height) return null;
    const center = (x,y) => [Math.round(x * innerWidth / width), Math.round(y * innerHeight / height)];
    function label(component) {
        return String(r.invokeInterface(component, "net/minecraft/network/chat/Component", "getString", "()Ljava/lang/String;", []));
    }
    const info = {width, height, title:label(call(screen, "getTitle", "()Lnet/minecraft/network/chat/Component;"))};
    function button(b) {
        if (!b || !r.getField(b, widget, "visible", "Z")) return null;
        const x = call(b, "getX", "()I") + call(b, "getWidth", "()I") / 2;
        const y = call(b, "getY", "()I") + call(b, "getHeight", "()I") / 2;
        const message = call(b, "getMessage", "()Lnet/minecraft/network/chat/Component;");
        return {label:message ? label(message) : "",
            active:!!r.getField(b, widget, "active", "Z"), point:center(x,y)};
    }
    if (mode === "summary") return {...info,name:r._getClassName(screen).split("/").pop()};
    if (mode === "pause") {
        const b = r.getField(screen, gui + "screens/PauseScreen", "disconnectButton", "L" + gui + "components/Button;");
        return {...info, disconnect:button(b)};
    }
    if (mode === "worlds" || mode === "createButton") {
        const owner = gui + "screens/worldselection/SelectWorldScreen";
        if (!r.isInstanceOf(screen, owner)) return null;
        if (mode === "createButton") {
            const createButton = r.getField(screen, owner, "createButton", "L" + gui + "components/Button;");
            return {...info, createButton:button(createButton)};
        }
        const list = r.getField(screen, owner, "list", "L" + gui + "screens/worldselection/WorldSelectionList;");
        const entries = call(list, "children", "()Ljava/util/List;");
        const size = r.invokeInterface(entries, "java/util/List", "size", "()I", []);
        if (!size) return null;
        const first = r.invokeInterface(entries, "java/util/List", "get", "(I)Ljava/lang/Object;", [0]);
        if (!r.isInstanceOf(first, gui + "screens/worldselection/WorldSelectionList$WorldListEntry")) return null;
        const x = call(list, "getRowLeft", "()I") + call(list, "getRowWidth", "()I") / 2;
        const y = (call(list, "getRowTop", "(I)I", [0]) + call(list, "getRowBottom", "(I)I", [0])) / 2;
        const b = r.getField(screen, owner, "playWorldButton", "L" + gui + "components/Button;");
        return {...info, size, first:call(first, "getLevelName", "()Ljava/lang/String;"), point:center(x,y), play:button(b),
            entry:[call(first,"getX","()I"),call(first,"getContentYMiddle","()I")],scale:[innerWidth/width,innerHeight/height]};
    }
    // Optional deep inspection for small destination lists. General menu
    // checks only count list entries, which can number in the thousands.
    if (mode === "destinations" || mode === "edit" || mode === "actions") {
        const buttons = [], inputs = [];
        const each = (parent,visit) => {
            const items = call(parent,"children","()Ljava/util/List;");
            const size = r.invokeInterface(items,"java/util/List","size","()I",[]);
            if (size > 256) throw Error("Too many entries to inspect");
            for (let i=0; i<size; i++)
                visit(r.invokeInterface(items,"java/util/List","get","(I)Ljava/lang/Object;",[i]));
        };
        const inspect = b => {
            if (!r.isInstanceOf(b,widget) || !r.getField(b,widget,"visible","Z")) return;
            if (r.isInstanceOf(b,gui+"components/AbstractButton")) {
                const info=button(b);
                if (mode==="actions") info.name=r._getClassName(b).split("/").pop();
                buttons.push(info);
            }
            if (mode !== "destinations" && r.isInstanceOf(b,gui+"components/EditBox"))
                inputs.push({...button(b),value:String(call(b,"getValue","()Ljava/lang/String;"))});
        };
        each(screen,b=>{
            inspect(b);
            if (mode !== "edit" && r.isInstanceOf(b,gui+"components/AbstractSelectionList") &&
                    r.getField(b,widget,"visible","Z")) {
                each(b,row=>{
                    if (r.isInstanceOf(row,gui+"components/events/ContainerEventHandler")) each(row,inspect);
                });
            }
        });
        return {...info,buttons,inputs,name:r._getClassName(screen).split("/").pop()};
    }
    if (mode === "buttons" || mode === "tooltips" || mode === "controls" || mode === "widgets") {
        const children = call(screen, "children", "()Ljava/util/List;");
        const size = r.invokeInterface(children, "java/util/List", "size", "()I", []);
        const buttons = [], tooltips = [], lists = [];
        for (let i = 0; i < size; ++i) {
            const b = r.invokeInterface(children, "java/util/List", "get", "(I)Ljava/lang/Object;", [i]);
            if (r.isInstanceOf(b, widget)) {
                if (mode === "tooltips") {
                    // Widgets may keep a tooltip in a field hiding AbstractWidget.tooltip.
                    const holder = r.getField(b,r._getClassName(b),"tooltip","L" + gui + "components/WidgetTooltipHolder;");
                    const tip = holder && call(holder,"get","()L" + gui + "components/Tooltip;");
                    const text = tip && r.getField(tip,gui + "components/Tooltip","message","Lnet/minecraft/network/chat/Component;");
                    if (text) tooltips.push(label(text));
                } else if (mode === "controls" && r.isInstanceOf(b,gui+"components/AbstractSelectionList")) {
                    if (r.getField(b,widget,"visible","Z")) {
                        const entries = call(b,"children","()Ljava/util/List;");
                        lists.push(r.invokeInterface(entries,"java/util/List","size","()I",[]));
                    }
                } else if (mode !== "controls" || r.isInstanceOf(b,gui+"components/AbstractButton")) {
                    // An input's accessible name can match a button label.
                    const item = button(b);
                    if (item && mode==="widgets") {
                        item.name=r._getClassName(b).split("/").pop();
                        if (r.isInstanceOf(b,gui+"screens/inventory/MerchantScreen$TradeOfferButton"))
                            item.offerIndex=call(b,"getIndex","()I");
                    }
                    if (item) buttons.push(item);
                }
            }
        }
        return {...info, buttons, tooltips,...(mode === "controls" ? {lists} : {})};
    }
    if (mode !== "slots" && mode !== "station" && mode !== "offers" && mode !== "service" && mode !== "contents" && mode !== "customFlag")
        throw Error("Unknown screen probe " + mode);
    if (!r.isInstanceOf(screen, playerMenu)) throw Error("Not a container screen");
    const player = r.getField(client, mc, "player", "Lnet/minecraft/client/player/LocalPlayer;");
    const inventory = call(player, "getInventory", "()Lnet/minecraft/world/entity/player/Inventory;");
    const menu = call(screen, "getMenu", "()Lnet/minecraft/world/inventory/AbstractContainerMenu;");
    const slots = r.getField(menu, "net/minecraft/world/inventory/AbstractContainerMenu", "slots", "Lnet/minecraft/core/NonNullList;");
    const size = call(slots, "size", "()I");
    const left = r.getField(screen, playerMenu, "leftPos", "I");
    const top = r.getField(screen, playerMenu, "topPos", "I");
    function readStack(s,outer=true) {
        if (call(s, "isEmpty", "()Z")) return null;
        const item = call(s, "getItem", "()Lnet/minecraft/world/item/Item;");
        const stack={id:String(call(item, "toString", "()Ljava/lang/String;")), count:call(s, "getCount", "()I")};
        if (mode==="customFlag") {
            const component="Lnet/minecraft/core/component/DataComponentType;";
            const type=r.getStatic("net/minecraft/core/component/DataComponents","CUSTOM_DATA",component);
            const data=call(s,"get","("+component+")Ljava/lang/Object;",[type]);
            if (data) {
                const tag=call(data,"copyTag","()Lnet/minecraft/nbt/CompoundTag;");
                if (call(tag,"contains","(Ljava/lang/String;)Z",[contentsOf]))
                    stack.flag=!!call(tag,"getBooleanOr","(Ljava/lang/String;Z)Z",[contentsOf,0]);
            }
        }
        if (mode==="contents" && outer && stack.id===contentsOf) {
            const component="Lnet/minecraft/core/component/DataComponentType;";
            const type=r.getStatic("net/minecraft/core/component/DataComponents","CONTAINER",component);
            const data=call(s,"get","("+component+")Ljava/lang/Object;",[type]);
            if (!data) throw Error("Missing container component");
            const stream=call(data,"nonEmptyItemCopyStream","()Ljava/util/stream/Stream;");
            const values=r.invokeInterface(stream,"java/util/stream/Stream","toArray","()[Ljava/lang/Object;",[]);
            stack.contents=Array.from(values,v=>readStack(v,false));
        }
        if (mode==="station" || mode==="service") {
            stack.damage=call(s,"getDamageValue","()I");
            stack.max=call(s,"getMaxStackSize","()I");
            if (mode==="service") stack.enchanted=!!call(s,"isEnchanted","()Z");
        }
        return stack;
    }
    if (mode==="offers") {
        if (!r.isInstanceOf(menu,"net/minecraft/world/inventory/MerchantMenu")) throw Error("Not a merchant menu");
        const offers=call(menu,"getOffers","()Lnet/minecraft/world/item/trading/MerchantOffers;");
        const n=call(offers,"size","()I");
        if (!n) return null;
        const rows=[];
        for (let i=0;i<n;i++) {
            const offer=call(offers,"get","(I)Ljava/lang/Object;",[i]);
            const item=name=>readStack(call(offer,name,"()"+stackType));
            rows.push({cost:item("getCostA"),extra:item("getCostB"),result:item("getResult"),
                uses:call(offer,"getUses","()I"),xp:call(offer,"getXp","()I")});
        }
        return {...info,rows,xp:call(menu,"getTraderXp","()I")};
    }
    const entries = [];
    for (let i = 0; i < size; ++i) {
        const slot = call(menu, "getSlot", "(I)L" + slotType + ";", [i]);
        if (!call(slot, "isActive", "()Z")) continue;
        const container = r.getField(slot, slotType, "container", "Lnet/minecraft/world/Container;");
        const x = left + r.getField(slot, slotType, "x", "I") + 8;
        const y = top + r.getField(slot, slotType, "y", "I") + 8;
        entries.push({index:i, slot:call(slot, "getContainerSlot", "()I"), player:container === inventory,
            point:center(x,y), stack:readStack(call(slot, "getItem", "()" + stackType))});
    }
    const area={x:left,y:top,w:r.getField(screen, playerMenu, "imageWidth", "I"),
        h:r.getField(screen, playerMenu, "imageHeight", "I"),scale:[innerWidth/width,innerHeight/height]};
    if (mode==="service") {
        info.name=r._getClassName(screen).split("/").pop();
        info.levels=r.getField(player,"net/minecraft/world/entity/player/Player","experienceLevel","I");
    }
    return {...info, area, slots:entries, carried:readStack(call(menu, "getCarried", "()" + stackType))};
}

// Return a blocking screen as soon as it is visible. A world can take
// minutes to generate, but no amount of waiting can answer a dialog.
export function openingState(s) {
    if (!s) return false;
    const screen=String(s.screenName || s.screen || "");
    if (screen==="ConfirmScreen" || screen==="DisconnectedScreen") return screen;
    return !screen && s.inWorld && !!s.player;
}

export function experimentalWorldButton(info) {
    const yes = info?.buttons?.filter(b => b.active && b.label === "Yes");
    if (info?.title !== "Warning! These settings are using experimental features" ||
        yes?.length !== 1 || !info.buttons.some(b => b.active && b.label === "No"))
        throw Error("Unrecognized experimental world prompt");
    return yes[0].point;
}

export function transferSlots(menu, item, withdraw = false) {
    if (menu.carried) throw Error("Cursor is not empty before transfer");
    const from = menu.slots.find(s => s.player !== withdraw && s.stack?.id === item);
    if (!from) throw Error("Missing source stack " + item);
    const to = menu.slots.find(s => s.player === withdraw && !s.stack);
    if (!to) throw Error("No empty destination slot");
    return {from, to};
}
