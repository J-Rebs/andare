# Andare

The hope for this project is to develop an easy to use, server in Go. The goal is to make it easier to develop new endpoints while standardizing how those endpoints are made. To keep things simple, the server will take in a yaml and use a factory to generate the necessary endpoints. 

Also, the server will at first be designed to only make requests against other HTTP endpoints. Overtime, the yaml format can be expanded to allow other types of requests to be added. Other considerations for things like caching are also to be done at a later point. 

The deployment will be based on OpenAPI, and it might be google already has something that can do something like this in google cloud, but this will require more looking into. 

In the long run, this project andare will serve as the basic template to produce servers in a standardized way on localhost. Deployment will be handled by a separate project called volare. Finally orchestration where multiple servers can be deployed and monitored at once will be a third project called danzare. 


