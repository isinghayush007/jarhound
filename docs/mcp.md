# MCP study notes

Plain-language notes on the Model Context Protocol (MCP), protocol version **2026-07-28**. That version changed a lot, so older tutorials may not match. The interactive version of this page is [mcp.html](mcp.html). The diagrams are Mermaid diagrams, so they follow GitHub's light or dark theme.

## MCP is one shared way for AI apps to use outside tools and data

MCP stands for Model Context Protocol. An AI model (an LLM) on its own can only read and write text. It can't open your files, check your calendar or book a flight. MCP gives the app around the model a standard way to do those things.

Think of it as a common language. HTTP lets any browser talk to any website. In the same way, MCP lets any AI app talk to any tool that speaks MCP.

The idea in three lines:

- The **host** is the AI app you use. It creates one **client** for each **server** it connects to.
- Each server offers **tools** (do something), **resources** (read something) and **prompts** (ready-made instructions).
- They talk in small JSON messages, and every request carries all the information needed to handle it.

```mermaid
flowchart LR
    subgraph host["Host: your AI app"]
        direction TB
        LLM["LLM"]
        C1["Client 1"]
        C2["Client 2"]
        C3["Client 3"]
        LLM --- C1
        LLM --- C2
        LLM --- C3
    end
    C1 --> F["Files server<br/>on your laptop"]
    C2 --> D["Database server<br/>on your laptop"]
    C3 --> S["Sentry server<br/>on the internet"]
```

## Without a standard, every app needs custom code for every tool

Say you have 3 AI apps and 4 tools. If each app connects to each tool in its own way, somebody writes 3 × 4 = 12 connectors. Every new tool means more work for every app.

With MCP, each app learns the protocol once and each tool gets one server. That is 3 + 4 = 7 pieces, and a new tool works with all the apps.

### What MCP does not do

MCP only covers how the app and the server talk. It doesn't decide which model you use, which tools the model gets to see, or whether an action is allowed. Those are the host's choices.

MCP doesn't even need an LLM. You could write a plain Java program that lists a server's tools and calls one.

```mermaid
flowchart TB
    subgraph without["Without MCP: 12 connectors"]
        direction LR
        A1["App 1"]
        A2["App 2"]
        A3["App 3"]
        F1["Files"]
        G1["GitHub"]
        S1["Slack"]
        D1["DB"]
        A1 --> F1 & G1 & S1 & D1
        A2 --> F1 & G1 & S1 & D1
        A3 --> F1 & G1 & S1 & D1
    end
    subgraph with["With MCP: 7 connectors"]
        direction LR
        A4["App 1"]
        A5["App 2"]
        A6["App 3"]
        M["MCP"]
        F2["Files"]
        G2["GitHub"]
        S2["Slack"]
        D2["DB"]
        A4 & A5 & A6 --> M
        M --> F2 & G2 & S2 & D2
    end
```

## Host, client and server each have one clear job

| Part | What it is | What it does | Example |
| --- | --- | --- | --- |
| Host | The AI app you open | Takes your request, talks to the LLM, creates the clients, asks for your permission, decides what the LLM sees | Claude Desktop, VS Code, or an AI app you build with Spring Boot or Python |
| Client | A small component inside the host. Think of the HTTP client inside a Spring Boot app | Talks to exactly one server. Adds the version and capabilities to every request. Passes answers back to the host | The object VS Code creates for the Sentry server |
| Server | A separate program | Offers tools, resources and prompts for one area, and does the real work when a tool is called | A PostgreSQL server that runs the SQL query |

### Two words that confuse people

- **The client is not the app.** The app is the host. The client is a connector living inside it.
- **"Server" does not mean a remote machine.** It means the program that serves context. It can run on your own laptop.

### Servers are kept apart on purpose

The full conversation stays with the host. A server gets only what it needs for the call in front of it. It can't read your chat, and it can't look into another server. If data from server A has to reach server B, it goes through the host.

This also keeps servers easy to build. The hard work (the model, permissions, combining results) sits in the host, so a server can do one thing well.

```mermaid
flowchart LR
    H["Host: sees everything<br/>your full chat · your approvals<br/>all tool lists · all results"]
    H -->|"searchFlights(…)"| T["Travel server<br/>sees only its call"]
    H -->|"checkWeather(…)"| W["Weather server<br/>sees only its call"]
```

## MCP has two layers: what is said, and how it travels

Think of a letter. The words inside are the data layer. The postal service is the transport layer. You can change how the letter is delivered without changing the words.

```mermaid
flowchart TB
    subgraph T["Transport layer (outer): how messages travel"]
        direction TB
        T1["Opening the connection · message boundaries · checking who you are"]
        subgraph D["Data layer (inner): what the messages mean"]
            direction TB
            D1["Discovery · tools · resources · prompts"]
            D2["Asking the user · notifications"]
        end
    end
```

The **transport layer** (outer) covers how messages travel: opening the connection, marking where each message starts and ends, and checking who you are. The **data layer** (inner) covers what the messages mean: discovery, tools, resources, prompts, asking the user, notifications.

### Why keep them separate?

Because MCP should not care whether the server is on your laptop or on the other side of the world. A request to fetch orders looks exactly the same in both cases. Only the way it is carried changes.

If you are building a server, you'll spend most of your time on the inner layer. The SDK handles most of the outer one.

### There are two standard transports

| Question | stdio | Streamable HTTP |
| --- | --- | --- |
| Where does the server run? | On the same machine. The client starts it as a child process | Usually somewhere else, as its own service |
| How do messages move? | One JSON message per line, through standard input and output | Each message is an HTTP POST to one address, such as `/mcp`. The reply is plain JSON or a stream (SSE) |
| How many clients? | Typically one | Typically many |
| How does login work? | Credentials come from the environment, such as an environment variable | Normal HTTP auth: bearer tokens, API keys, custom headers. MCP recommends OAuth for getting tokens |
| Good for | Local files, local databases, developer tools. There is no network delay | Shared services such as Sentry |

> **Common stdio bug:** printing debug text to standard output. That channel is only for MCP messages, so a stray `print()` breaks it. Write logs to `stderr`.

## JSON-RPC means "run this method with these inputs", written in JSON

### First, what is RPC?

RPC stands for **Remote Procedure Call**. Suppose an Order Service wants to call a method in a Payment Service:

`paymentService.processPayment(orderId, amount)`

But the Payment Service runs in another process, maybe on another machine. You can't call its method directly. So you send a message that describes the call. The other side runs the method and sends the result back.

JSON-RPC 2.0 is a simple standard for what that message looks like. MCP uses it for everything.

### There are only three kinds of message

- **Request:** please do this. It has an `id` and expects an answer. In MCP, only the client sends these.
- **Response:** here is the answer. It has the same `id`, plus either a `result` or an `error`. In MCP, only the server sends these.
- **Notification:** just so you know. It has no `id`, and nobody replies.

A plain JSON-RPC request:

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "getOrders",
  "params": { "customerId": 123 }
}
```

| Field | Meaning |
| --- | --- |
| `jsonrpc` | The version of JSON-RPC. Always 2.0 |
| `id` | A label for this request, so the answer can be matched to it |
| `method` | What to run |
| `params` | The inputs |

In plain words: "Run getOrders for customer 123. This is request 1."

### Why does the id matter?

Suppose the client sends three requests at the same time. The answers can come back in any order. The `id` tells the client which answer belongs to which request.

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Server
    C->>S: id 1: getOrders
    C->>S: id 2: getCustomer
    C->>S: id 3: getOrderStatus
    S-->>C: answer for id 3
    S-->>C: answer for id 1
    S-->>C: answer for id 2
    Note over C,S: The id matches each answer to its request
```

### Then what does MCP add?

JSON-RPC knows nothing about tools, resources or prompts. It only says how a message is shaped. MCP says what the messages mean.

That is why you won't see `"method": "getOrders"` in MCP. To run a tool, the method is always `tools/call`, and `getOrders` is one of its inputs. Every server is called the same way, whatever its tools are named. The server then finds the right function by name.

## Every request stands on its own

MCP is **stateless**. The server must not rely on anything it remembers from an earlier request, even one on the same connection. So each request carries a small `_meta` block:

- **protocolVersion** (required): which version of MCP the client is speaking.
- **clientCapabilities** (required): what the client can do, for example ask the user a question.
- **clientInfo** (recommended): the client's name and version, for logs.

If a required field is missing, the server rejects the request with error `-32602`.

The benefit is easy scaling. Any copy of the server can handle any request, because nothing is stored on one particular copy.

A complete request:

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "server/discover",
  "params": {
    "_meta": {
      "io.modelcontextprotocol/protocolVersion":
        "2026-07-28",
      "io.modelcontextprotocol/clientInfo": {
        "name": "example-client",
        "version": "1.0.0"
      },
      "io.modelcontextprotocol/clientCapabilities": {
        "elicitation": {}
      }
    }
  }
}
```

### What if a server needs to remember something?

It hands out an id. A shopping server's `create_basket` tool returns `bsk_a1b2c3`, and the model passes that id back when it calls `add_item`. The memory is in the open, as a normal argument.

```mermaid
flowchart TB
    subgraph old["Older versions: handshake, then a session"]
        direction LR
        OC["Client"] -->|"initialize, then requests"| OS["Server<br/>remembers you"]
    end
    subgraph new["2026-07-28: no session at all"]
        direction LR
        NC["Client"]
        NC -->|"request + _meta"| SA["Server copy A"]
        NC -->|"request + _meta"| SB["Server copy B"]
        NC -->|"request + _meta"| SC["Server copy C"]
    end
```

> **Check your SDK's version first.** Many SDKs, servers and examples still use the older handshake. Examples online also often leave out `_meta` in requests and `resultType` in results. This version requires both.

### Discovery: asking a server what it can do

`server/discover` returns the versions the server accepts, its capabilities, and optional instructions. Every server must support it, but the client doesn't have to call it. A client can send any request straight away and deal with a version error if it gets one. The error lists the versions that do work, so the client can retry.

Both sides must stick to what the other has declared. If a client didn't say it supports `elicitation`, the server can't ask the user a question.

## A server can offer three things: tools, resources and prompts

The easiest way to tell them apart is to ask who decides to use it: the **model** decides to call a **tool**, the **app** decides to attach a **resource**, and **you** choose to run a **prompt**.

```mermaid
flowchart LR
    M["The model"] -->|"decides to call"| T["Tool<br/>an action that can change things<br/>getOrders, sendEmail"]
    A["The app"] -->|"decides to attach"| R["Resource<br/>data to read, changes nothing<br/>calendar://events/2027-06"]
    U["You"] -->|"choose to run"| P["Prompt<br/>a ready-made instruction with blanks<br/>/plan-vacation"]
```

Take a database server. The tool runs a query, the resource is the table layout, and the prompt shows the model good example queries.

### Tools: things the model can do

A tool is a function with a name, a description and a typed input. The client lists tools with `tools/list` and runs one with `tools/call`.

- **name:** the exact id used in the call. Make it clear: `calculator_arithmetic` is better than `calculate`.
- **title:** a friendly name for people.
- **description:** tells the model what the tool does and when to use it.
- **inputSchema:** which inputs are allowed and which are required, in JSON Schema.
- **outputSchema** (optional): the shape of the answer. The data then comes back in `structuredContent`.

Results come back as a list of content items: text, images, audio, or links to resources.

One tool, as returned by `tools/list`:

```json
{
  "name": "getOrders",
  "title": "Get orders",
  "description": "Fetch all orders for a customer",
  "inputSchema": {
    "type": "object",
    "properties": {
      "customerId": {
        "type": "integer",
        "description": "Customer ID"
      }
    },
    "required": ["customerId"]
  }
}
```

### When a tool fails, there are two kinds of error

| Kind | When | How it looks | Can the model fix it? |
| --- | --- | --- | --- |
| Protocol error | Unknown tool, broken request, server fault | A JSON-RPC `error`, such as code `-32602` | Usually not |
| Tool error | The API failed, a date was in the past, a business rule said no | A normal result with `isError: true` and a message | Often yes. The model reads the message and tries again, so write clear ones |

### Resources: things the app can read

A resource is read-only data with its own address (a URI). The app decides what to do with it: pass in all of it, pick the useful part, or search it first.

- **Direct resource:** a fixed address. `calendar://events/2027-06` is the calendar for June 2027.
- **Resource template:** an address with blanks. `weather://forecast/{city}/{date}` works for any city and date.

Servers can also help fill in the blanks. If you type "Par" for the city, `completion/complete` may suggest Paris or Park City.

### Prompts: templates the user picks

A prompt is a saved instruction with blanks to fill in. Apps often show prompts as slash commands or buttons. A prompt never runs by itself. You have to pick it.

You choose `/plan-vacation` and enter New York, Barcelona, the dates and a budget. The server returns a full, well-written message that tells the model what to do and in what order.

Prompt arguments have no types. Every value is sent as text, so the description should say what format you expect, such as YYYY-MM-DD.

### Should it be a tool or a resource?

| What you need | Use |
| --- | --- |
| Update a customer's address | Tool. It changes something |
| Create a Jira ticket | Tool. It changes something |
| Read the database schema | Resource. It is background information |
| Read a documentation file | Resource. It is background information |
| Fetch a customer's details | Either. Make it a tool if the model should decide when to look, or a resource if the app should attach it |

A resource doesn't have to be a fixed file. The server can build its content fresh each time someone reads it.

### Server instructions: a note to the model

A server can include a short `instructions` text in its discovery answer, such as "Call searchFlights before bookVacation. Search results expire after 10 minutes." It helps, but the model may never see it or may ignore it. Real limits and permissions belong in the server's code.

## A client can offer one thing back: asking the user

Sometimes a server is halfway through a job and needs a person. "Shall I really book this for $3,000?" This is called **elicitation**.

The server never contacts you directly, and it can't start a request of its own. It answers the client's call with "I need more input". The client asks you, then sends the same call again with your answer attached. MCP calls this a **multi round-trip request** (MRTR). It works for `tools/call`, `resources/read` and `prompts/get`.

```mermaid
sequenceDiagram
    participant U as You
    participant C as Client
    participant S as Travel server
    C->>S: bookVacation, id 1
    S-->>C: input_required + requestState
    Note over C,S: The first call has ended. The server keeps nothing open.
    C->>U: "Confirm $3,000?"
    U-->>C: "Yes, window seat"
    C->>S: bookVacation, id 2 + answer + requestState
    S->>S: Books the trip
    S-->>C: complete
```

Between steps 2 and 5 the server is not waiting or holding anything open. The first call has already ended.

### Details worth remembering

- The retry is a new request with a new `id`.
- `requestState` is the server's own bookmark. The client sends it back exactly as it came, without reading or changing it.
- The server must treat that bookmark as untrusted when it returns, because someone could have changed it. Sign it if it matters.
- You can accept, decline or cancel. For anything except a yes, the server must not go ahead.
- The client declares the modes it supports in its `elicitation` capability, and the server may only use those. An empty object means form mode only; `{"form": {}, "url": {}}` means both. If the client didn't declare the mode the server needs, the server returns a `MissingRequiredClientCapabilityError`.

### What the messages look like

Step 2: the server needs input (shortened):

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "resultType": "input_required",
    "inputRequests": {
      "bookingConfirmation": {
        "method": "elicitation/create",
        "params": {
          "mode": "form",
          "message": "Confirm the Barcelona trip: $3,000?",
          "requestedSchema": {
            "type": "object",
            "properties": {
              "confirmBooking": { "type": "boolean" }
            },
            "required": ["confirmBooking"]
          }
        }
      }
    },
    "requestState": "opaque-string-from-the-server"
  }
}
```

Step 5: the retry carries the answer:

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "method": "tools/call",
  "params": {
    "name": "bookVacation",
    "arguments": {
      "outboundFlight": "EX101",
      "returnFlight": "EX102"
    },
    "inputResponses": {
      "bookingConfirmation": {
        "action": "accept",
        "content": { "confirmBooking": true }
      }
    },
    "requestState": "opaque-string-from-the-server"
  }
}
```

### There are two ways to ask

| Mode | What happens | Use it for |
| --- | --- | --- |
| Form | The client shows a small form built from the server's schema | Confirmations and choices, such as window or aisle. Never passwords, API keys, tokens or card details |
| URL | The client shows you a link and opens it only if you agree. What you type there never passes through the client or the model | Logins, payments, anything sensitive |

A simple rule: if the model can find the answer in the chat, make it a tool parameter. If a person has to decide, use elicitation.

### Old features you should not use in new code

These were deprecated in 2026-07-28. They still exist, but they can be removed in the first version released on or after 2027-07-28.

| Feature | What it did | Do this now |
| --- | --- | --- |
| Roots | The client told the server which folders it could work in | Pass folders or files as tool parameters, resource URIs or server settings |
| Sampling | The server asked the client's model for a completion | Call a model provider's API directly from the server |
| Logging | The server sent log messages through MCP | Write to `stderr` (stdio), or use OpenTelemetry |

## The LLM learns about tools from the host, not from the server

This part is easy to miss. The LLM doesn't know MCP or JSON-RPC. Two different interfaces are at work, and the host translates between them.

```mermaid
sequenceDiagram
    participant L as LLM
    participant H as Host
    participant S as MCP server
    S->>H: tools/list answer
    H->>L: your question + tool list
    L->>H: "call getOrders with 123"
    H->>S: tools/call
    S->>H: result
    H->>L: result, added to the chat
```

### How does the host tell the LLM?

It sends the tool definitions along with your question. Notice that they usually go in their own `tools` field. They are not pasted into the chat messages.

### Does the LLM remember the tools?

No. Think of the LLM as a function with two inputs, the conversation and the available tools. The next time the host calls it, the host has to supply both again.

So tool definitions usually go out with **every** LLM call, even the one that only carries a tool result back. The host keeps its own copy, so it doesn't have to ask the MCP server each time.

| Who | What it holds |
| --- | --- |
| MCP server | The real tool code and its definitions |
| Host | A saved copy of the definitions from all servers |
| LLM | Only what the host sends in this call |

What the host sends to the LLM (general shape):

```json
{
  "model": "some-llm",
  "messages": [
    {
      "role": "user",
      "content": "Fetch all orders placed by customer 123."
    }
  ],
  "tools": [
    {
      "name": "getOrders",
      "description": "Fetch all orders for a customer",
      "parameters": {
        "type": "object",
        "properties": {
          "customerId": { "type": "integer" }
        },
        "required": ["customerId"]
      }
    }
  ]
}
```

The exact field names depend on the provider. Claude's API, for example, uses `input_schema` instead of `parameters`.

## One question, from start to finish

You ask: "Fetch all orders placed by customer 123." The orders live in a PostgreSQL database, and an MCP server sits in front of it.

```mermaid
sequenceDiagram
    participant U as You
    participant H as Host
    participant L as LLM
    participant C as Client
    participant S as Orders server
    C->>S: tools/list
    S-->>C: getOrders, getCustomer
    U->>H: "Orders for 123?"
    H->>L: question + tools
    L-->>H: call getOrders(123)
    H->>C: pass the call to the right client
    C->>S: tools/call getOrders
    S->>S: Runs the SQL query
    S-->>C: orders 101 and 102
    C-->>H: result
    H->>L: question + result
    L-->>H: final answer
    H-->>U: "Two orders: …"
```

The LLM never touches the database. It only decides which tool to use and with what inputs. The host, client and server do the rest.

Step 5: what the LLM writes. This is not MCP yet:

```json
{
  "name": "getOrders",
  "arguments": { "customerId": 123 }
}
```

Step 7: the client turns it into MCP (`_meta` left out):

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "method": "tools/call",
  "params": {
    "name": "getOrders",
    "arguments": { "customerId": 123 }
  }
}
```

Inside the server: ordinary code:

```java
public List<Order> getOrders(Long customerId) {
    return orderRepository.findByCustomerId(customerId);
}
```

Step 8: the answer (`_meta` left out):

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "result": {
    "resultType": "complete",
    "content": [
      {
        "type": "text",
        "text": "Order 101: 2500. Order 102: 1500."
      }
    ]
  }
}
```

Before it runs anything, the server checks the inputs against the tool's schema. Then look at `resultType` in the answer. `complete` means the job is done. `input_required` means the server needs more input before it can finish.

## Clients stay up to date with a timer and a subscription

Caching and notifications are two halves of the same job. The timer says how long a saved answer can be trusted. The subscription says when to throw it away early.

### The timer: caching

Six operations can be cached, and every `complete` answer from them must carry two hints:

- `server/discover`
- `tools/list` and `prompts/list`
- `resources/list`, `resources/templates/list` and `resources/read`

The answer marked `input_required` is not cached. Neither is a retry that carries `inputResponses` or `requestState`, because it depends on the user's answers rather than the request alone.

- `ttlMs`: how long the answer stays fresh, in milliseconds. 300000 means five minutes. It is a hint, not a promise.
- `cacheScope`: who can share the saved copy. `public` means anyone. `private` means only the same signed-in user.

A saved answer belongs to the method and the parameters that produced it. A `resources/read` for one URI never answers a request for another URI, and a list page's cursor is part of the key too.

A cacheable `tools/list` result (shortened):

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "resultType": "complete",
    "tools": [
      { "name": "getOrders", "description": "Fetch all orders" }
    ],
    "ttlMs": 300000,
    "cacheScope": "public"
  }
}
```

### What the TTL values mean

| ttlMs | What the client should do |
| --- | --- |
| Positive | Treat the answer as fresh until `now < t_received + ttlMs`. It is a freshness check, not a polling timer |
| `0` or missing | Treat it as immediately stale and fetch again when needed |
| Negative | Ignore it and treat it as `0`. Servers must send `0` or more |

Two allowances: a client may fetch again before the TTL ends if it has a reason to think the data changed, and may serve the old copy if a fresh fetch fails. When a list is paginated, each page is cached on its own clock and starts fresh when it arrives. If a cursor stops working, drop all the cached pages and start over.

### What the scope values mean

| cacheScope | Who may serve the saved copy | Typical use |
| --- | --- | --- |
| `public` | Anyone, including shared gateways and proxies. The answer holds no user-specific data | Tool, prompt and template lists that look the same for every user |
| `private` | Only callers with the same authorization. Never shared across access tokens | Resource reads that depend on who is signed in, or lists filtered per user |

> **Scope is not a permission check.** A `public` answer may be shared even when it came from an authenticated endpoint. Servers still need their own access control on every primitive.

### The subscription: notifications

A client can ask to be told when something changes. It opens one long-lived `subscriptions/listen` request and names what it cares about: the tool list, the prompt list, the resource list, or specific resources.

The notification only says that something changed. The client then fetches the new list itself. If a cached list hasn't expired yet, a change notification still makes it out of date at once.

Notifications can get lost, for example when a connection drops. So don't depend on them alone. Check again when the timer runs out.

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Server
    C->>S: subscriptions/listen (toolsListChanged)
    S-->>C: subscriptions/acknowledged
    S->>S: Later: a tool is added
    S-->>C: tools/list_changed
    C->>S: tools/list
    S-->>C: the new list
```

The server sends only the types the client asked for. Each message carries the id of the listen request, so the client knows which subscription it belongs to.

### What about slow jobs?

- **Progress:** the client adds a `progressToken` to its request. The server can then send updates such as "50 of 100" while it works.
- **Tasks** (an optional extension): for jobs that take minutes or longer, the server returns a task id straight away. The client checks back later and collects the result, even after a restart.

## The real value shows when servers work together

You run "Plan a vacation": New York to Barcelona, 15 to 22 June, $3,000, two people. Three servers help, and none of them knows about the others.

```mermaid
sequenceDiagram
    participant A as Your AI app
    participant T as Travel
    participant W as Weather
    participant C as Calendar + email
    A->>T: prompts/get plan-vacation
    A->>C: read calendar for June
    A->>T: read preferences, past trips
    A->>T: searchFlights
    A->>T: searchHotels
    A->>W: checkWeather
    A->>T: bookVacation
    T-->>A: "Please confirm"
    A->>T: bookVacation + your yes
    A->>C: createCalendarEvent
    A->>C: sendEmail
```

Prompt first, then resources, then tools. In step 8, the travel server stops and asks you to confirm before it books anything.

The prompt came from the travel server, yet it led the model to use the weather server. That works because the host puts the tools from all three servers into one list for the model.

## With hundreds of tools, the host must choose what the LLM sees

MCP lets a host discover tools and call them. It doesn't say which ones to show the LLM. That choice belongs to the host.

### Why not just show everything?

Every tool definition takes up space in the context window, which is the LLM's working memory. Suppose you connect 100 servers with 10 tools each, and each definition takes 150 tokens:

**1,000 tools × 150 tokens = 150,000 tokens.** That is 75% of a 200,000-token window, before anyone has asked a question.

This causes three problems:

- **Space:** less room for the conversation and the results.
- **Cost:** more input tokens usually means a bigger bill.
- **Mistakes:** with similar names, such as `notification-send-user` and `notification-send-channel`, the LLM picks the wrong tool more often.

### A real example from Anthropic

Five servers bring 58 tools and about 55,000 tokens:

| Server | Tools | Tokens |
| --- | --- | --- |
| GitHub | 35 | 26K |
| Slack | 11 | 21K |
| Sentry | 5 | 3K |
| Grafana | 5 | 3K |
| Splunk | 2 | 2K |

### Six ways a host can choose

| Way | How it works | Good | Watch out |
| --- | --- | --- | --- |
| Show all | Send every tool and let the LLM pick | Simple. Fine for a small set | Breaks down with hundreds of tools |
| Simple rules | If the question contains "order", show the order tools | Easy to build | Misses "recent purchases", which means the same thing |
| Meaning search | Turn the question and the tool descriptions into embeddings (lists of numbers that capture meaning) and pick the closest | Understands different wording | The closest match isn't always right, so take the top few |
| Small LLM as router | A cheaper LLM reads a short list of servers and picks the relevant ones. The main LLM sees only their tools | Handles requests that need several systems | One more LLM call, so extra time and cost |
| Categories | Group tools into Database, Communication, Projects. Pick the group first, then the tool | Easy to understand | Someone has to keep the groups tidy |
| Search tool | Give the LLM one tool that searches for other tools | Starts tiny, and the LLM looks things up when it needs them | Adds a search step before the real call |

### Meaning search, by example

The question is "Show me the recent purchases of customer 123". No tool mentions "purchases" in its name, yet the right one comes first (made-up scores, to show the idea):

- `getOrders` — 0.92
- `getCustomer` — 0.71
- `sendSlackMessage` — 0.18
- `createJiraTicket` — 0.12

### Search tool, step by step

```mermaid
sequenceDiagram
    participant L as LLM
    participant H as Host
    participant S as Orders server
    L->>H: search_tools("orders")
    H-->>L: getOrders definition
    L->>H: getOrders(123)
    H->>S: tools/call getOrders
    S-->>H: 2 orders
    H-->>L: 2 orders
```

This is called progressive tool discovery. The LLM starts with only `search_tools`. You build that tool in the host. It is not an MCP method.

The MCP docs suggest showing all tools while the list is small, and switching to discovery once definitions take up about 1% to 5% of the context window.

## Anthropic built three fixes into the Claude API

These are features of Claude, not of MCP. The MCP docs recommend the first two ideas to any host.

### Fix 1: Tool Search Tool

This is the search tool idea, ready to use. You mark a tool with `defer_loading: true`, and Claude loads its definition only after finding it in a search.

Keep your three to five most-used tools always loaded. Search looks at names and descriptions, so write them clearly.

Context use: loading all 50+ tools first takes about 77K tokens; searching when needed takes about 8.7K tokens.

### Fix 2: Programmatic Tool Calling

Normally each tool result goes back through the model, even when the model needs only a small part of it. With this fix, the model writes a short script. The script calls the tools, does the sums and returns only the final answer.

Example: "Who went over their Q3 travel budget?" For 20 people, that is 20 expense lookups and more than 2,000 expense lines.

```mermaid
flowchart LR
    subgraph direct["Direct calls"]
        direction LR
        M1["Model"] -->|"20+ calls"| T1["Tools"]
        T1 -->|"2,000+ lines"| M1
    end
    subgraph script["With a script"]
        direction LR
        M2["Model"] -->|"one script"| SC["Script<br/>in a sandbox"]
        SC -->|"2 to 3 names"| M2
        SC -->|"tool calls"| T2["Tools"]
        T2 -->|"2,000+ lines"| SC
    end
```

The big pile of data still moves, but it stops at the script and never fills the model's context.

The kind of script the model writes (shortened):

```python
team = await get_team_members("engineering")

# Fetch everyone's expenses at the same time
expenses = await asyncio.gather(*[
    get_expenses(m["id"], "Q3") for m in team
])

exceeded = []
for member, exp in zip(team, expenses):
    total = sum(e["amount"] for e in exp)
    limit = budgets[member["level"]]["travel_limit"]  # budgets fetched earlier
    if total > limit:
        exceeded.append({"name": member["name"], "spent": total, "limit": limit})

print(json.dumps(exceeded))  # only this reaches the model
```

### Fix 3: Tool Use Examples

A schema says what is allowed, but not what is normal. Is the date "2024-11-06" or "Nov 6, 2024"? Is the user id "12345" or "USR-12345"? Add one to five realistic sample calls in `input_examples` and the model copies the pattern. Show a full one, a partial one and a minimal one.

### Which one do you need? Start with your biggest problem

| Your problem | Use | Setting | Anthropic's test results | Skip it when |
| --- | --- | --- | --- | --- |
| Tool definitions fill the context | Tool Search Tool | `defer_loading` | Accuracy on MCP tests with many tools: Opus 4 from 49% to 74%, Opus 4.5 from 79.5% to 88.1% | You have fewer than 10 tools, or use all of them every time |
| Big results fill the context | Programmatic Tool Calling | `allowed_callers` | 37% fewer tokens on complex research (43,588 to 27,297 on average) | It is one simple call, or the model needs to read every result |
| Wrong or badly formed parameters | Tool Use Examples | `input_examples` | Complex parameters right 90% of the time, up from 72% | The tool has one obvious parameter |

> **The article is from November 2025.** It shows a beta header and `code_execution_20250825`. The current Claude docs ask for `code_execution_20260120` or later for Programmatic Tool Calling, so copy settings from the docs, not from the article.

If you run model-written scripts, use a sandbox with no network access, keep passwords and tokens in the host, and check permission for each call. Approving the script does not approve everything it does.

## MCP sits on top of your REST and gRPC services. It doesn't replace them

Suppose your company already has a flight search service with a REST API. Ordinary apps keep calling it as before. For an AI assistant, you put a small MCP server in front of it.

The flight search service doesn't know MCP exists. Nothing in it has to change.

```mermaid
flowchart LR
    AI["AI app<br/>host + client"] -->|"MCP"| M["Flight MCP server<br/>offers searchFlights"]
    M -->|"REST or gRPC"| F["Flight search service"]
    O["Ordinary app"] -->|"REST or gRPC, same as before"| F
    F --- DB[("DB")]
```

### JSON-RPC and gRPC both make remote calls. What is the difference?

JSON-RPC only defines the shape of the messages. gRPC is a full framework. You describe your service in a `.proto` file, and it generates the client and server code for you.

| Question | JSON-RPC 2.0 | gRPC |
| --- | --- | --- |
| What is it? | A message format | A complete framework |
| What do messages look like? | JSON text you can read | Usually Protobuf, which is compact binary |
| How do they travel? | Any way you like: HTTP, stdio, WebSocket | HTTP/2 |
| Where is the contract? | Not part of JSON-RPC. MCP adds one with JSON Schema | In the `.proto` file |
| Do you generate code? | Not needed | Yes, normally |
| Is streaming built in? | No. It depends on the transport | Yes, in both directions |
| Best for | Simple connections between many different systems | Fast, strictly typed calls between your own services |

### Why does JSON-RPC suit MCP?

MCP has to connect with everything from a small script on your laptop to a big cloud service. JSON works in almost every language, it is easy to read when something breaks, and it needs no generated code. It also travels equally well over stdio and HTTP. An LLM often takes seconds to answer, so the extra speed of a binary format would hardly be noticed.

## Tools can do real things, so keep a person in control

MCP standardises how the two sides talk. It doesn't make a tool call safe. That part is up to you.

### If you build a server

- Check every input. Don't trust it because a model sent it.
- Check permissions in code, on every call.
- Limit how often tools can be called.
- Clean the output before you return it.
- Over HTTP, check the `Origin` header. When running locally, listen only on `127.0.0.1`. This stops a random website from reaching your local server.

### If you build a host or client

- Show which tools the model can use, and when one is running.
- Ask before sensitive actions, such as `deleteCustomer`, and show the exact inputs first.
- Check results before giving them to the model. They come from outside.
- Set timeouts and keep a log of tool calls.
- Don't trust the name in `serverInfo` for security. The server wrote it about itself and nobody checked it.

## Cheat sheet

| Method | What it does | Cacheable | Can ask the user |
| --- | --- | --- | --- |
| `server/discover` | Get versions, capabilities and instructions | Yes | No |
| `tools/list` | List the tools | Yes | No |
| `tools/call` | Run a tool | No | Yes |
| `resources/list` | List fixed resources | Yes | No |
| `resources/templates/list` | List resource addresses with blanks | Yes | No |
| `resources/read` | Read one resource | Yes | Yes |
| `prompts/list` | List the prompts | Yes | No |
| `prompts/get` | Get one prompt, filled in | No | Yes |
| `completion/complete` | Suggest values while typing | No | No |
| `subscriptions/listen` | Open a stream of change notifications | No | No |

### Easy to get wrong

- **"The LLM calls the server."** No. The LLM asks, and the host calls through a client.
- **"The LLM remembers my tools."** No. The host sends the definitions again with each call.
- **"MCP replaces REST or gRPC."** No. An MCP server often calls them behind the scenes.
- **"One client can talk to many servers."** No. It is always one client per server.
- **"You must start with a handshake."** Not any more. `server/discover` is optional for the client.
- **"Resources are tools that read."** Not quite. The app chooses resources, the model chooses tools. A tool can also read data.
- **"The server can message me whenever it wants."** No. It can only reply, or send notifications tied to a request the client made.

### Try it yourself

The quickest way to make this stick is to build a tiny server and watch the messages.

1. Write a small MCP server, in Java for example, with two tools: `getCustomer(customerId)` and `getOrders(customerId)`.
2. Start the MCP Inspector with `npx @modelcontextprotocol/inspector` and connect it to your server.
3. List the tools, call one, and read the JSON-RPC messages that go back and forth.

## Sources

- ChatGPT conversation "Explaining MCP Architecture and JSON RPC", which set the running example and the style
- [MCP docs: Architecture overview](https://modelcontextprotocol.io/docs/2026-07-28/learn/architecture)
- [MCP docs: Understanding MCP servers](https://modelcontextprotocol.io/docs/2026-07-28/learn/server-concepts)
- [MCP docs: Understanding MCP clients](https://modelcontextprotocol.io/docs/2026-07-28/learn/client-concepts)
- [MCP specification: Architecture](https://modelcontextprotocol.io/specification/2026-07-28/architecture), plus its pages on the base protocol, transports, multi round-trip requests, subscriptions, progress, caching, tools and deprecated features
- [MCP docs: Client best practices](https://modelcontextprotocol.io/docs/2026-07-28/develop/clients/client-best-practices)
- [Anthropic: Introducing advanced tool use](https://www.anthropic.com/research/advanced-tool-use) (24 November 2025)
- [Claude docs: Programmatic tool calling](https://platform.claude.com/docs/en/agents-and-tools/tool-use/programmatic-tool-calling)
- [MCP docs: Tasks extension](https://modelcontextprotocol.io/extensions/tasks/overview) and [MCP Inspector](https://modelcontextprotocol.io/docs/2026-07-28/tools/inspector)
- [gRPC docs: Introduction](https://grpc.io/docs/what-is-grpc/introduction/)

The 3 apps and 4 tools, the 100 servers, and customer 123 are made-up examples.
